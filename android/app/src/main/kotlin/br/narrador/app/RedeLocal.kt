package br.narrador.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Descoberta de endereço IP local em interfaces Wi-Fi/Ethernet (nunca celular ou VPN)
 * e anúncio mDNS/NSD `_narrador._tcp` com TXT `v=1`.
 */
object RedeLocal {

    private const val TAG = "NarradorRede"

    /**
     * Retorna o IP local da interface Wi-Fi ou Ethernet ativa (preferindo IPv4),
     * ou `null` se o aparelho não estiver conectado a uma rede local.
     */
    fun obterIpLocalWifiOuEthernet(context: Context): String? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            val redes = linkedSetOf<android.net.Network>()
            cm.activeNetwork?.let { redes.add(it) }
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { redes.add(it) }

            var ipv6Fallback: String? = null
            for (rede in redes) {
                val caps = cm.getNetworkCapabilities(rede) ?: continue
                val ehLocal = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!ehLocal || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue

                val props = cm.getLinkProperties(rede) ?: continue
                for (linkAddr in props.linkAddresses) {
                    val addr = linkAddr.address
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                    if (addr is Inet4Address) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank()) return host
                    } else if (addr is Inet6Address && ipv6Fallback == null) {
                        val host = addr.hostAddress?.substringBefore('%')
                        if (!host.isNullOrBlank()) ipv6Fallback = host
                    }
                }
            }
            if (ipv6Fallback != null) return ipv6Fallback
        }

        return obterIpPorNetworkInterface()
    }

    private fun obterIpPorNetworkInterface(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        var ipv4QualquerLocal: String? = null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val ativo = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
            if (!ativo) continue
            val nome = iface.name.orEmpty().lowercase()
            val ehWifiOuEth = nome.startsWith("wlan") || nome.startsWith("eth") || nome.startsWith("en")
            val ignorar = nome.startsWith("rmnet") ||
                nome.startsWith("ccmni") ||
                nome.startsWith("tun") ||
                nome.startsWith("ppp") ||
                nome.startsWith("dummy") ||
                nome.startsWith("lo")
            if (ignorar) continue

            val enderecos = iface.inetAddresses
            while (enderecos.hasMoreElements()) {
                val addr = enderecos.nextElement()
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) continue
                if (addr is Inet4Address && addr.isSiteLocalAddress) {
                    val ip = addr.hostAddress ?: continue
                    if (ehWifiOuEth) return ip
                    if (ipv4QualquerLocal == null) ipv4QualquerLocal = ip
                }
            }
        }
        return ipv4QualquerLocal
    }

    class AnunciadorNsd(context: Context) {

        private val nsdManager: NsdManager? =
            context.applicationContext.getSystemService(NsdManager::class.java)
        private val lock = Any()
        private var listenerAtivo: NsdManager.RegistrationListener? = null

        fun registrar(
            porta: Int,
            aoMudarEstado: (registrado: Boolean) -> Unit,
        ) {
            cancelar()
            val manager = nsdManager ?: run {
                aoMudarEstado(false)
                return
            }

            val info = NsdServiceInfo().apply {
                serviceName = "Narrador"
                serviceType = TIPO_SERVICO
                port = porta
                setAttribute("v", "1")
            }

            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    Log.i(TAG, "NSD registrado: ${serviceInfo.serviceName} (${serviceInfo.serviceType}) porta=$porta")
                    aoMudarEstado(true)
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Falha ao registrar NSD: erro=$errorCode")
                    synchronized(lock) {
                        if (listenerAtivo === this) listenerAtivo = null
                    }
                    aoMudarEstado(false)
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    Log.i(TAG, "NSD removido: ${serviceInfo.serviceName}")
                    aoMudarEstado(false)
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Falha ao remover NSD: erro=$errorCode")
                    aoMudarEstado(false)
                }
            }

            synchronized(lock) {
                listenerAtivo = listener
            }
            try {
                manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Throwable) {
                Log.w(TAG, "Erro ao anunciar serviço NSD: ${e.message}")
                synchronized(lock) {
                    if (listenerAtivo === listener) listenerAtivo = null
                }
                aoMudarEstado(false)
            }
        }

        fun cancelar() {
            val manager = nsdManager ?: return
            val listener = synchronized(lock) {
                val atual = listenerAtivo
                listenerAtivo = null
                atual
            } ?: return
            try {
                manager.unregisterService(listener)
            } catch (e: Throwable) {
                Log.w(TAG, "Erro ao cancelar NSD: ${e.message}")
            }
        }

        companion object {
            const val TIPO_SERVICO: String = "_narrador._tcp."
        }
    }
}
