package br.narrador.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import br.narrador.cliente.TIPO_SERVICO_NSD
import java.util.concurrent.atomic.AtomicBoolean

data class ServidorDescoberto(
    val nome: String,
    val host: String,
    val porta: Int,
)

/**
 * Descoberta mDNS/NSD do serviço `_narrador._tcp` na rede local.
 * Resolve serviços em fila (Android só permite um `resolveService` por vez em versões antigas).
 */
class DescobertaNsd(
    context: Context,
    private val aoAtualizar: (List<ServidorDescoberto>) -> Unit,
) {
    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(NsdManager::class.java)
    private val lock = Any()
    private val ativos = LinkedHashMap<String, ServidorDescoberto>()
    private val filaResolve = ArrayDeque<NsdServiceInfo>()
    private val resolvendo = AtomicBoolean(false)
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun iniciar() {
        parar()
        val manager = nsdManager ?: run {
            LogTv.aviso("NsdManager indisponível neste dispositivo.")
            return
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                LogTv.info("Descoberta NSD iniciada: $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val tipo = serviceInfo.serviceType.orEmpty()
                if (!tipo.contains("_narrador._tcp")) return
                LogTv.info("NSD encontrado: ${serviceInfo.serviceName}")
                enfileirarResolucao(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val nome = serviceInfo.serviceName ?: return
                LogTv.info("NSD perdido: $nome")
                val lista = synchronized(lock) {
                    ativos.remove(nome)
                    ativos.values.toList()
                }
                aoAtualizar(lista)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                LogTv.info("Descoberta NSD parada: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                LogTv.erro("Falha ao iniciar descoberta NSD ($serviceType): código $errorCode")
                parar()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                LogTv.erro("Falha ao parar descoberta NSD ($serviceType): código $errorCode")
            }
        }

        discoveryListener = listener
        try {
            manager.discoverServices(TIPO_SERVICO_NSD, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            LogTv.erro("Exceção ao iniciar descoberta NSD", e)
            discoveryListener = null
        }
    }

    fun parar() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        synchronized(lock) {
            filaResolve.clear()
        }
        try {
            nsdManager?.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            LogTv.aviso("Erro ao parar descoberta NSD: ${e.message}")
        }
    }

    private fun enfileirarResolucao(info: NsdServiceInfo) {
        synchronized(lock) {
            filaResolve.addLast(info)
        }
        processarProximaResolucao()
    }

    private fun processarProximaResolucao() {
        val manager = nsdManager ?: return
        if (!resolvendo.compareAndSet(false, true)) return

        val proximo = synchronized(lock) {
            if (filaResolve.isEmpty()) null else filaResolve.removeFirst()
        }
        if (proximo == null) {
            resolvendo.set(false)
            return
        }

        try {
            @Suppress("DEPRECATION")
            manager.resolveService(
                proximo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        LogTv.aviso("Falha ao resolver NSD ${serviceInfo.serviceName}: código $errorCode")
                        resolvendo.set(false)
                        processarProximaResolucao()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val hostAddr = serviceInfo.host?.hostAddress
                        val porta = serviceInfo.port
                        val nome = serviceInfo.serviceName ?: "Narrador"
                        if (!hostAddr.isNullOrBlank() && porta > 0) {
                            val item = ServidorDescoberto(
                                nome = nome,
                                host = hostAddr.substringBefore('%'),
                                porta = porta,
                            )
                            LogTv.info("NSD resolvido: ${item.nome} -> ${item.host}:${item.porta}")
                            val lista = synchronized(lock) {
                                ativos[nome] = item
                                ativos.values.toList()
                            }
                            aoAtualizar(lista)
                        }
                        resolvendo.set(false)
                        processarProximaResolucao()
                    }
                },
            )
        } catch (e: Exception) {
            LogTv.erro("Exceção ao resolver serviço NSD", e)
            resolvendo.set(false)
            processarProximaResolucao()
        }
    }
}
