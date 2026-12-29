/**
 * Coordenador principal da interface web do Narrador.
 */

import { renderizarBiblioteca, paletaLivro } from "./biblioteca.js";
import {
  OndaCapitulo,
  renderizarCapituloPagina,
  aplicarDestaquePalavra,
  renderizarSumario,
} from "./leitor.js";
import { Tocador } from "./tocador.js";

const PREFS_CHAVE = "narrador_prefs_v1";

function detectarTemaSistema() {
  return window.matchMedia?.("(prefers-color-scheme: dark)")?.matches ? "escuro" : "claro";
}

function carregarPrefs() {
  const padrao = {
    tema: detectarTemaSistema(),
    fonte: "atkinson",
    tamanho: 22,
    entrelinha: 1.65,
    largura: 68,
    velocidade: 1.0,
    volume: 1.0,
    voz: "",
    modo: "pagina",
    destacarPalavra: true,
  };
  try {
    const bruto = localStorage.getItem(PREFS_CHAVE);
    if (!bruto) return padrao;
    return { ...padrao, ...JSON.parse(bruto) };
  } catch {
    return padrao;
  }
}

function salvarPrefs(prefs) {
  try {
    localStorage.setItem(PREFS_CHAVE, JSON.stringify(prefs));
  } catch {}
}

function formatarVelocidade(v) {
  return `${Number(v).toFixed(1).replace(".", ",")}×`;
}

function formatarTempoRestante(charsRestantes, velocidade) {
  // ~14 caracteres/segundo em 1.0x
  const seg = Math.max(0, Math.round(charsRestantes / (14 * Math.max(0.5, velocidade))));
  if (seg < 60) return `${seg} s restantes`;
  const min = Math.floor(seg / 60);
  if (min < 60) return `${min} min restantes`;
  const h = Math.floor(min / 60);
  const m = min % 60;
  return `${h}h${String(m).padStart(2, "0")} restantes`;
}

function formatarEspaco(bytes) {
  const b = Math.max(0, Number(bytes) || 0);
  if (b === 0) return "0 KB";
  if (b < 1024) return "1 KB";
  if (b < 1024 * 1024) return `${Math.round(b / 1024)} KB`;
  if (b < 1024 * 1024 * 1024) return `${(b / (1024 * 1024)).toFixed(1).replace(".", ",")} MB`;
  return `${(b / (1024 * 1024 * 1024)).toFixed(2).replace(".", ",")} GB`;
}

function formatarTempoPreparo(segundos) {
  if (segundos == null || !Number.isFinite(segundos)) return "";
  const s = Math.max(0, Math.round(segundos));
  if (s < 60) return "Falta menos de 1 minuto";
  const min = Math.round(s / 60);
  if (min === 1) return "Falta cerca de 1 minuto";
  if (min < 60) return `Faltam cerca de ${min} minutos`;
  const h = Math.floor(min / 60);
  const m = min % 60;
  if (m === 0) return h === 1 ? "Falta cerca de 1 hora" : `Faltam cerca de ${h} horas`;
  return `Faltam cerca de ${h} h ${m} min`;
}

const FONTES_CSS = {
  atkinson: '"Atkinson Hyperlegible Next", system-ui, sans-serif',
  literata: '"Literata", Georgia, serif',
  opendyslexic: '"OpenDyslexic", system-ui, sans-serif',
  bricolage: '"Bricolage Grotesque", system-ui, sans-serif',
};

const el = (id) => document.getElementById(id);

const ui = {
  telaBiblioteca: el("tela-biblioteca"),
  telaLeitor: el("tela-leitor"),
  avisoBiblioteca: el("aviso-biblioteca"),
  destaqueRecente: el("destaque-recente"),
  estanteContainer: el("estante-container"),
  bibliotecaVazia: el("biblioteca-vazia"),
  formatosSuportados: el("formatos-suportados"),

  btnColarTexto: el("btn-colar-texto"),
  btnImportarArquivos: el("btn-importar-arquivos"),
  btnImportarVazia: el("btn-importar-vazia"),
  btnColarVazia: el("btn-colar-vazia"),
  inputArquivos: el("input-arquivos"),

  btnVoltar: el("btn-voltar"),
  tituloLivro: el("leitor-titulo-livro"),
  tituloCapitulo: el("leitor-titulo-capitulo"),
  btnPrepararLivro: el("btn-preparar-livro"),
  btnModoFoco: el("btn-modo-foco"),
  btnSumario: el("btn-sumario"),
  btnAparencia: el("btn-aparencia"),
  btnAtalhos: el("btn-atalhos"),
  btnExcluirLeitor: el("btn-excluir-livro-leitor"),

  areaLeitura: el("area-leitura"),
  bannerStatus: el("banner-status-leitor"),
  textoStatus: el("texto-status-leitor"),
  btnTentarNovamente: el("btn-tentar-novamente"),
  bannerTrecho: el("banner-trecho"),
  textoTrecho: el("texto-trecho"),
  textoPagina: el("texto-pagina"),
  textoFoco: el("texto-foco"),
  focoAnterior: el("foco-anterior"),
  focoAtual: el("foco-atual"),
  focoProxima: el("foco-proxima"),
  btnVoltarLeitura: el("btn-voltar-leitura"),

  tocador: el("tocador"),
  ondaCanvas: el("onda-capitulo"),
  ondaTooltip: el("onda-tooltip"),
  tocadorPosicao: el("tocador-posicao"),
  tocadorRestante: el("tocador-restante"),
  tocadorPreparando: el("tocador-preparando"),

  btnCapAnterior: el("btn-cap-anterior"),
  btnFraseAnterior: el("btn-frase-anterior"),
  btnTocarPausar: el("btn-tocar-pausar"),
  iconeTocar: el("icone-tocar"),
  iconePausar: el("icone-pausar"),
  btnFraseProxima: el("btn-frase-proxima"),
  btnCapProximo: el("btn-cap-proximo"),

  selectVoz: el("select-voz"),
  btnVelMenos: el("btn-vel-menos"),
  valorVelocidade: el("valor-velocidade"),
  btnVelMais: el("btn-vel-mais"),
  selectTimer: el("select-timer"),
  inputVolume: el("input-volume"),

  btnOpcoesMobile: el("btn-opcoes-mobile"),
  tocadorMotivo: el("tocador-motivo"),
  painelOpcoesMobile: el("painel-opcoes-mobile"),
  btnFecharOpcoesMobile: el("btn-fechar-opcoes-mobile"),
  selectVozMobile: el("select-voz-mobile"),
  inputVelocidadeMobile: el("input-velocidade-mobile"),
  valorVelocidadeMobile: el("valor-velocidade-mobile"),
  selectTimerMobile: el("select-timer-mobile"),
  inputVolumeMobile: el("input-volume-mobile"),
  valorVolumeMobile: el("valor-volume-mobile"),
  btnAtalhosMobile: el("btn-atalhos-mobile"),
  btnExcluirMobile: el("btn-excluir-mobile"),

  painelSumario: el("painel-sumario"),
  btnFecharSumario: el("btn-fechar-sumario"),
  inputBuscaSumario: el("input-busca-sumario"),
  listaSumario: el("lista-sumario"),

  painelPreparar: el("painel-preparar"),
  btnFecharPreparar: el("btn-fechar-preparar"),
  prepararVoz: el("preparar-voz"),
  btnAmostraVoz: el("btn-amostra-voz"),
  prepararAmostraErro: el("preparar-amostra-erro"),
  prepararEstado: el("preparar-estado"),
  prepararBarra: el("preparar-barra"),
  prepararBarraCheia: el("preparar-barra-cheia"),
  prepararFrases: el("preparar-frases"),
  prepararEspaco: el("preparar-espaco"),
  prepararTempo: el("preparar-tempo"),
  prepararModoJanela: el("preparar-modo-janela"),
  prepararAviso: el("preparar-aviso"),
  btnPrepararAcao: el("btn-preparar-acao"),
  btnBaixarCapitulo: el("btn-baixar-capitulo"),
  prepararDicaCap: el("preparar-dica-cap"),
  btnApagarAudio: el("btn-apagar-audio"),

  modalApagarAudio: el("modal-apagar-audio"),
  textoConfirmarApagarAudio: el("texto-confirmar-apagar-audio"),
  btnCancelarApagarAudio: el("btn-cancelar-apagar-audio"),
  btnConfirmarApagarAudio: el("btn-confirmar-apagar-audio"),

  painelAparencia: el("painel-aparencia"),
  btnFecharAparencia: el("btn-fechar-aparencia"),
  selectFonte: el("select-fonte"),
  inputTamanho: el("input-tamanho"),
  valorTamanho: el("valor-tamanho"),
  inputEntrelinha: el("input-entrelinha"),
  valorEntrelinha: el("valor-entrelinha"),
  inputLargura: el("input-largura"),
  valorLargura: el("valor-largura"),
  checkDestacarPalavra: el("check-destacar-palavra"),

  modalColarTexto: el("modal-colar-texto"),
  formColarTexto: el("form-colar-texto"),
  btnFecharColar: el("btn-fechar-colar"),
  btnCancelarColar: el("btn-cancelar-colar"),
  inputTituloTexto: el("input-titulo-texto"),
  inputCorpoTexto: el("input-corpo-texto"),
  erroColarTexto: el("erro-colar-texto"),

  modalExcluir: el("modal-excluir"),
  textoConfirmarExcluir: el("texto-confirmar-excluir"),
  btnCancelarExcluir: el("btn-cancelar-excluir"),
  btnConfirmarExcluir: el("btn-confirmar-excluir"),

  modalAtalhos: el("modal-atalhos"),
  btnFecharAtalhos: el("btn-fechar-atalhos"),

  overlayArrastar: el("overlay-arrastar"),
  backdropPainel: el("backdrop-painel"),
  toast: el("toast"),
};

const prefs = carregarPrefs();
const estado = {
  livros: [],
  formatos: null,
  vozes: [],
  livroAtivo: null,
  capRenderizado: -1,
  mapaFrases: new Map(),
  listaFrases: [],
  somaCharsRestantes: [],
  fraseDestacada: -1,
  rolagemManual: false,
  rolagemAutoAte: 0,
  livroParaExcluir: null,
  pollTimer: null,
  pollIntervaloMs: 0,
  geracao: null,
  geracaoCarregando: false,
  aguardandoTrecho: null,
  ultimoEstadoGeracao: null,
  pollGeracaoTimer: null,
  ultimoBotaoPainel: null,
  progressoTimer: null,
  progressoPendente: null,
  toastTimer: null,
};

const amostraAudio = new Audio();
let amostraBlobUrl = null;
let amostraAbort = null;
let amostraCarregando = false;
let amostraTocando = false;

let onda = null;

function mostrarToast(msg) {
  ui.toast.textContent = msg;
  ui.toast.hidden = false;
  clearTimeout(estado.toastTimer);
  estado.toastTimer = setTimeout(() => {
    ui.toast.hidden = true;
  }, 3600);
}

function aplicarPrefsNaTela() {
  document.documentElement.setAttribute("data-tema", prefs.tema);
  document.documentElement.style.setProperty("--fonte-leitura", FONTES_CSS[prefs.fonte] || FONTES_CSS.atkinson);
  document.documentElement.style.setProperty("--tamanho-leitura", `${prefs.tamanho}px`);
  document.documentElement.style.setProperty("--entrelinha-leitura", String(prefs.entrelinha));
  document.documentElement.style.setProperty("--largura-coluna", `${prefs.largura}ch`);

  document.querySelectorAll(".opcao-chip[data-tema]").forEach((btn) => {
    btn.classList.toggle("ativo", btn.dataset.tema === prefs.tema);
  });
  ui.selectFonte.value = prefs.fonte;
  ui.inputTamanho.value = String(prefs.tamanho);
  ui.valorTamanho.textContent = `${prefs.tamanho} px`;
  ui.inputEntrelinha.value = String(prefs.entrelinha);
  ui.valorEntrelinha.textContent = Number(prefs.entrelinha).toFixed(2).replace(".", ",");
  ui.inputLargura.value = String(prefs.largura);
  ui.valorLargura.textContent = `${prefs.largura} ch`;
  ui.checkDestacarPalavra.checked = Boolean(prefs.destacarPalavra);

  ui.valorVelocidade.textContent = formatarVelocidade(prefs.velocidade);
  ui.inputVelocidadeMobile.value = String(prefs.velocidade);
  ui.valorVelocidadeMobile.textContent = formatarVelocidade(prefs.velocidade);

  ui.inputVolume.value = String(prefs.volume);
  ui.inputVolumeMobile.value = String(prefs.volume);
  ui.valorVolumeMobile.textContent = `${Math.round(prefs.volume * 100)}%`;

  atualizarModoLeitura();
}

function atualizarModoLeitura() {
  const foco = prefs.modo === "foco";
  ui.btnModoFoco.setAttribute("aria-pressed", String(foco));
  ui.textoPagina.hidden = foco;
  ui.textoFoco.hidden = !foco;
  if (foco) {
    ui.btnVoltarLeitura.hidden = true;
    atualizarTextoFoco();
  }
}

function aplicarCorLivro(corIndice) {
  const pal = paletaLivro(corIndice);
  const root = document.documentElement.style;
  root.setProperty("--cor-livro", pal.fundo);
  root.setProperty("--cor-texto-livro", pal.texto);
  root.setProperty("--cor-livro-btn-icone", pal.btnTexto);
  if (pal.tintaEscura) {
    root.setProperty("--cor-chip-livro", "rgba(20, 18, 43, 0.14)");
    root.setProperty("--cor-chip-livro-hover", "rgba(20, 18, 43, 0.28)");
    root.setProperty("--cor-trilha-onda", "rgba(20, 18, 43, 0.28)");
    root.setProperty("--cor-onda-cheia", "#14122B");
  } else {
    root.setProperty("--cor-chip-livro", "rgba(255, 255, 255, 0.18)");
    root.setProperty("--cor-chip-livro-hover", "rgba(255, 255, 255, 0.34)");
    root.setProperty("--cor-trilha-onda", "rgba(255, 255, 255, 0.34)");
    root.setProperty("--cor-onda-cheia", "#FFFFFF");
  }

  // Fundo de destaque suave mantendo AA nos 3 temas
  const tema = prefs.tema;
  if (tema === "escuro") {
    root.setProperty("--cor-destaque-frase", `color-mix(in srgb, ${pal.fundo} 28%, #100F1F)`);
  } else if (tema === "sepia") {
    root.setProperty("--cor-destaque-frase", `color-mix(in srgb, ${pal.fundo} 18%, #F5EFE1)`);
  } else {
    root.setProperty("--cor-destaque-frase", `color-mix(in srgb, ${pal.fundo} 16%, #F2F3FA)`);
  }

  if (onda) {
    onda.definirCores(
      pal.tintaEscura ? "#14122B" : "#FFFFFF",
      pal.tintaEscura ? "rgba(20, 18, 43, 0.28)" : "rgba(255, 255, 255, 0.34)"
    );
  }
}

function atualizarTextoFoco() {
  const f = estado.fraseDestacada;
  const lista = estado.listaFrases;
  const atual = lista[f];
  const ant = f > 0 ? lista[f - 1] : null;
  const prox = f + 1 < lista.length ? lista[f + 1] : null;
  ui.focoAnterior.textContent = ant ? ant.texto : "";
  ui.focoAtual.textContent = atual ? atual.texto : "";
  ui.focoProxima.textContent = prox ? prox.texto : "";
}

function atualizarInfoTocador() {
  const total = estado.listaFrases.length;
  const atual = Math.max(0, estado.fraseDestacada);
  ui.tocadorPosicao.textContent = total > 0 ? `Frase ${atual + 1} / ${total}` : "Frase 0 / 0";
  const rest = estado.somaCharsRestantes[atual] || 0;
  ui.tocadorRestante.textContent = total > 0 ? formatarTempoRestante(rest, prefs.velocidade) : "—";
}

function rolarParaFrase(elFrase, instantaneo = false) {
  if (!elFrase || !ui.areaLeitura) return;
  const area = ui.areaLeitura;
  const areaRect = area.getBoundingClientRect();
  const fraseRect = elFrase.getBoundingClientRect();
  const alvoTop = area.scrollTop + (fraseRect.top - areaRect.top) - (area.clientHeight - fraseRect.height) / 2;
  estado.rolagemAutoAte = Date.now() + 900;
  area.scrollTo({
    top: Math.max(0, alvoTop),
    behavior: instantaneo ? "auto" : "smooth",
  });
}

function destacarFrase(indice, rolar = true, instantaneo = false) {
  const antigo = estado.fraseDestacada;
  if (antigo !== -1 && antigo !== indice) {
    const infoAnt = estado.mapaFrases.get(antigo);
    if (infoAnt) {
      aplicarDestaquePalavra(infoAnt.el, infoAnt, 0, false);
      delete infoAnt.el.dataset.palavraIdx;
    }
  }

  estado.fraseDestacada = indice;
  for (const [idx, info] of estado.mapaFrases.entries()) {
    info.el.classList.toggle("atual", idx === indice);
    info.el.classList.toggle("lida", idx < indice);
  }

  if (prefs.modo === "foco") {
    atualizarTextoFoco();
  } else if (rolar && !estado.rolagemManual) {
    const info = estado.mapaFrases.get(indice);
    if (info?.el) {
      rolarParaFrase(info.el, instantaneo);
    }
  }

  if (onda) onda.definirEstado(indice, tocador.estado.tocando);
  atualizarInfoTocador();
}

function agendarProgresso(capitulo, frase) {
  if (!estado.livroAtivo) return;
  estado.progressoPendente = { livroId: estado.livroAtivo.id, capitulo, frase };
  // No máximo um envio por segundo, sem adiar: frases curtas seguidas não podem calar o servidor.
  if (estado.progressoTimer) return;
  estado.progressoTimer = setTimeout(() => {
    enviarProgressoAgora(false);
  }, 1000);
}

function enviarProgressoAgora(keepalive = false) {
  clearTimeout(estado.progressoTimer);
  estado.progressoTimer = null;
  const p = estado.progressoPendente;
  if (!p) return;
  estado.progressoPendente = null;
  fetch(`/api/livros/${encodeURIComponent(p.livroId)}/progresso`, {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ capitulo: p.capitulo, frase: p.frase }),
    keepalive,
  }).catch(() => {});
}

const tocador = new Tocador({
  onEstado: (est) => {
    const ativo = est.tocando || est.carregando; // entre uma frase e outra também está lendo
    ui.iconeTocar.hidden = ativo;
    ui.iconePausar.hidden = !ativo;
    ui.btnTocarPausar.setAttribute("aria-label", ativo ? "Pausar" : "Ouvir");
    if (onda) onda.definirEstado(estado.fraseDestacada, est.tocando);
  },
  onPreparando: (sim) => {
    ui.tocadorPreparando.hidden = !sim;
  },
  onAguardandoTrecho: (info) => {
    estado.aguardandoTrecho = info;
    if (!info) {
      ui.bannerTrecho.hidden = true;
      return;
    }
    ui.textoTrecho.textContent = "Preparando este trecho…";
    ui.bannerTrecho.hidden = false;
    // Sem consulta imediata: com o livro "pronto", ela repetiria o 409 em laço. O intervalo basta.
    atualizarPollingGeracaoLeitor();
  },
  onBloqueado: () => {
    atualizarEstadoBotaoTocar();
  },
  onErro: (msg) => {
    if (!msg) {
      ui.bannerStatus.hidden = true;
      ui.btnTentarNovamente.hidden = true;
      return;
    }
    ui.textoStatus.textContent = msg;
    ui.btnTentarNovamente.hidden = false;
    ui.bannerStatus.hidden = false;
  },
  onAviso: (msg) => mostrarToast(msg),
  onTimer: (modo) => {
    ui.selectTimer.value = modo;
    ui.selectTimerMobile.value = modo;
  },
  onVelocidade: (v) => {
    prefs.velocidade = v;
    salvarPrefs(prefs);
    ui.valorVelocidade.textContent = formatarVelocidade(v);
    ui.inputVelocidadeMobile.value = String(v);
    ui.valorVelocidadeMobile.textContent = formatarVelocidade(v);
    atualizarInfoTocador();
  },
  onVolume: (v) => {
    prefs.volume = v;
    salvarPrefs(prefs);
    ui.inputVolume.value = String(v);
    ui.inputVolumeMobile.value = String(v);
    ui.valorVolumeMobile.textContent = `${Math.round(v * 100)}%`;
  },
  onFraseAtiva: async (cap, frase) => {
    if (!estado.livroAtivo) return;
    if (cap !== estado.capRenderizado) {
      const dadosCap = tocador.obterCapituloCache(cap);
      if (dadosCap) {
        aplicarCapituloNaTela(dadosCap);
      } else {
        await carregarERenderizarCapitulo(cap);
      }
    }
    destacarFrase(frase, true);
    agendarProgresso(cap, frase);
  },
  onProgressoAudio: (fracao) => {
    if (!prefs.destacarPalavra) return;
    const f = estado.fraseDestacada;
    const info = estado.mapaFrases.get(f);
    if (prefs.modo === "foco") {
      if (info) aplicarDestaquePalavra(ui.focoAtual, info, fracao, true);
    } else if (info) {
      aplicarDestaquePalavra(info.el, info, fracao, true);
    }
  },
});

// Exposição de estado para verificação automatizada
Object.defineProperty(window, "__narrador", {
  configurable: true,
  get() {
    const est = tocador.estado;
    return {
      capitulo: est.capitulo,
      frase: est.frase,
      tocando: est.tocando,
      audioCapitulo: est.audioCapitulo,
      audioFrase: est.audioFrase,
      podeTocar: est.podeTocar,
      aguardandoTrecho: est.aguardandoTrecho,
      pronto: Boolean(estado.geracao?.pronto),
      modo: estado.geracao?.modo || null,
    };
  },
});

onda = new OndaCapitulo(ui.ondaCanvas, ui.ondaTooltip, (idx) => {
  if (!estado.livroAtivo) return;
  tocador.irPara(estado.capRenderizado, idx, tocador.estado.tocando || true);
});

function aplicarCapituloNaTela(dadosCap) {
  estado.capRenderizado = dadosCap.indice;
  ui.tituloCapitulo.textContent = dadosCap.titulo || `Capítulo ${dadosCap.indice + 1}`;
  const res = renderizarCapituloPagina(ui.textoPagina, dadosCap, (idx) => {
    tocador.irPara(dadosCap.indice, idx, true);
  });
  estado.mapaFrases = res.mapaFrases;
  estado.listaFrases = res.listaFrases;
  estado.rolagemManual = false;
  ui.btnVoltarLeitura.hidden = true;

  // Pré-calcula caracteres restantes para o estimador de tempo
  const rest = new Array(res.listaFrases.length).fill(0);
  let soma = 0;
  for (let i = res.listaFrases.length - 1; i >= 0; i--) {
    soma += res.listaFrases[i].texto.length;
    rest[i] = soma;
  }
  estado.somaCharsRestantes = rest;
  onda.definirFrases(res.listaFrases);
  renderizarPainelPreparar();
}

async function carregarERenderizarCapitulo(capIndice) {
  if (!estado.livroAtivo) return null;
  const resp = await fetch(`/api/livros/${encodeURIComponent(estado.livroAtivo.id)}/capitulos/${capIndice}`);
  if (!resp.ok) throw new Error("Não foi possível carregar este capítulo.");
  const dadosCap = await resp.json();
  tocador.registrarCapitulo(dadosCap);
  aplicarCapituloNaTela(dadosCap);
  return dadosCap;
}

function transicionar(fn) {
  if (document.startViewTransition && !window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches) {
    document.startViewTransition(fn);
  } else {
    fn();
  }
}

async function abrirLivro(livroId, tocarAgora = false) {
  try {
    const resp = await fetch(`/api/livros/${encodeURIComponent(livroId)}`);
    if (!resp.ok) {
      mostrarToast("Livro não encontrado.");
      voltarParaBiblioteca();
      return;
    }
    const livro = await resp.json();
    estado.livroAtivo = livro;
    estado.capRenderizado = -1;
    estado.fraseDestacada = -1;
    window.location.hash = `#/livro/${encodeURIComponent(livro.id)}`;

    aplicarCorLivro(livro.cor);
    ui.tituloLivro.textContent = livro.titulo || "Sem título";
    ui.bannerStatus.hidden = true;
    ui.bannerTrecho.hidden = true;
    pararAmostraVoz();

    const capInicial = Math.max(0, Math.min(livro.capitulo || 0, Math.max(0, (livro.capitulos?.length || 1) - 1)));
    const fraseInicial = Math.max(0, livro.frase || 0);

    gerenciarPolling(false, false);
    estado.geracao = null;
    estado.geracaoCarregando = true;
    estado.aguardandoTrecho = null;
    estado.ultimoEstadoGeracao = null;
    tocador.definirLivro(livro, capInicial, fraseInicial);
    await carregarERenderizarCapitulo(capInicial);
    atualizarEstadoBotaoTocar();
    await consultarGeracaoAtual();

    transicionar(() => {
      ui.telaBiblioteca.hidden = true;
      ui.telaLeitor.hidden = false;
      requestAnimationFrame(() => {
        destacarFrase(fraseInicial, true, true);
      });
    });

    if (tocarAgora && estado.geracao?.pronto) {
      tocador.irPara(capInicial, fraseInicial, true);
    }
  } catch (err) {
    mostrarToast(err?.message || "Erro ao abrir o livro.");
  }
}

function voltarParaBiblioteca() {
  fecharPaineis();
  pararPollingGeracaoLeitor();
  pararAmostraVoz();
  enviarProgressoAgora(false);
  tocador.parar();
  estado.livroAtivo = null;
  estado.geracao = null;
  estado.geracaoCarregando = false;
  estado.aguardandoTrecho = null;
  estado.ultimoEstadoGeracao = null;
  ui.bannerTrecho.hidden = true;
  ui.btnPrepararLivro.classList.remove("btn-preparar-ativo");
  if (window.location.hash) {
    history.replaceState(null, "", window.location.pathname);
  }
  transicionar(() => {
    ui.telaLeitor.hidden = true;
    ui.telaBiblioteca.hidden = false;
  });
  carregarBiblioteca();
}

async function carregarBiblioteca() {
  try {
    const resp = await fetch("/api/livros");
    if (!resp.ok) throw new Error("Não foi possível carregar a biblioteca.");
    estado.livros = await resp.json();
    ui.avisoBiblioteca.hidden = true;
    renderizarBiblioteca({
      livros: estado.livros,
      formatos: estado.formatos,
      vozAtual: prefs.voz,
      elementos: {
        destaque: ui.destaqueRecente,
        estante: ui.estanteContainer,
        vazia: ui.bibliotecaVazia,
        formatosEl: ui.formatosSuportados,
      },
      acoes: {
        abrir: (id, tocar) => abrirLivro(id, tocar),
        excluir: (livro) => pedirConfirmacaoExcluir(livro),
      },
    });
    const temProcessando = estado.livros.some((l) => l.status === "processando");
    const temGerando = estado.livros.some((l) =>
      Array.isArray(l.geracoes) && l.geracoes.some((g) => g.estado === "gerando")
    );
    gerenciarPolling(temProcessando, temGerando);
  } catch (err) {
    ui.avisoBiblioteca.textContent = err?.message || "Erro ao consultar o servidor.";
    ui.avisoBiblioteca.hidden = false;
  }
}

function gerenciarPolling(temProcessando, temGerando = false) {
  const alvoMs = temProcessando ? 1000 : (temGerando ? 3000 : 0);
  if (alvoMs === estado.pollIntervaloMs && (alvoMs === 0 || estado.pollTimer)) {
    return;
  }
  if (estado.pollTimer) {
    clearInterval(estado.pollTimer);
    estado.pollTimer = null;
  }
  estado.pollIntervaloMs = alvoMs;
  if (alvoMs > 0) {
    estado.pollTimer = setInterval(() => {
      if (!ui.telaBiblioteca.hidden) {
        carregarBiblioteca();
      }
    }, alvoMs);
  }
}

/** Vozes com emoção não acompanham a leitura: o livro precisa ser preparado antes. */
function vozLenta() {
  return estado.vozes.find((v) => v.id === prefs.voz)?.motor === "chatterbox";
}

function nomeVozAtual() {
  const encontrada = estado.vozes.find((v) => v.id === prefs.voz);
  return encontrada ? (encontrada.nome || encontrada.id) : (prefs.voz || "Padrão");
}

function pararPollingGeracaoLeitor() {
  if (estado.pollGeracaoTimer) {
    clearInterval(estado.pollGeracaoTimer);
    estado.pollGeracaoTimer = null;
  }
}

function atualizarPollingGeracaoLeitor() {
  const painelAberto = !ui.painelPreparar.hidden;
  const preparoAtivo = estado.geracao?.estado === "gerando";
  const esperandoTrecho = Boolean(estado.aguardandoTrecho);
  const deveConsultar = Boolean(
    !ui.telaLeitor.hidden && estado.livroAtivo && (painelAberto || preparoAtivo || esperandoTrecho)
  );
  if (deveConsultar && !estado.pollGeracaoTimer) {
    estado.pollGeracaoTimer = setInterval(() => {
      consultarGeracaoAtual();
    }, 2000);
  } else if (!deveConsultar && estado.pollGeracaoTimer) {
    pararPollingGeracaoLeitor();
  }
}

function percentualGeracao(g) {
  if (!g) return 0;
  if (typeof g.porcentagem === "number" && Number.isFinite(g.porcentagem)) {
    return Math.max(0, Math.min(100, Math.round(g.porcentagem)));
  }
  const prontas = g.prontas ?? 0;
  const total = g.total ?? 0;
  return total > 0 ? Math.max(0, Math.min(100, Math.round((prontas / total) * 100))) : 0;
}

function motivoBloqueioTocar(g) {
  if (estado.geracaoCarregando) {
    return "Verificando estado desta voz…";
  }
  if (!g) {
    return "Prepare o livro nesta voz para ouvir.";
  }
  if (g.pronto) {
    return "";
  }
  const pct = percentualGeracao(g);
  if (g.estado === "gerando") {
    return `Preparando ${pct}%. Aguarde ficar pronto para ouvir.`;
  }
  if (g.estado === "pausado") {
    return `Preparo pausado (${pct}%). Retome para ouvir.`;
  }
  if (g.estado === "erro") {
    return g.mensagem || "O preparo falhou. Abra “Preparar livro” para tentar de novo.";
  }
  return "Prepare o livro nesta voz para ouvir.";
}

function atualizarEstadoBotaoTocar() {
  const g = estado.geracao;
  const pronto = Boolean(!estado.geracaoCarregando && g?.pronto);
  tocador.definirPodeTocar(pronto);
  ui.btnTocarPausar.disabled = !pronto;

  if (pronto) {
    ui.tocadorMotivo.textContent = "";
    ui.tocadorMotivo.hidden = true;
    ui.btnTocarPausar.title = "Tocar ou pausar (Espaço)";
  } else {
    const motivo = motivoBloqueioTocar(g);
    ui.tocadorMotivo.textContent = motivo;
    ui.tocadorMotivo.hidden = !motivo;
    ui.btnTocarPausar.title = motivo;
  }
}

function renderizarPainelPreparar() {
  const nomeVoz = nomeVozAtual();
  ui.prepararVoz.textContent = nomeVoz;
  const g = estado.geracao;
  const prontas = g?.prontas ?? 0;
  const total = g?.total ?? 0;
  const pct = percentualGeracao(g);
  const est = g?.estado ?? null;
  const modo = g?.modo ?? "inteiro";
  const pronto = Boolean(g?.pronto);

  ui.prepararAviso.hidden = !vozLenta() || pronto;
  ui.prepararModoJanela.hidden = modo !== "janela";
  ui.btnPrepararLivro.classList.toggle("btn-preparar-ativo", est === "gerando");

  ui.prepararEstado.classList.remove("erro");
  if (estado.geracaoCarregando) {
    ui.prepararEstado.textContent = "Verificando estado desta voz…";
  } else if (est === "gerando") {
    ui.prepararEstado.textContent = `Preparando ${pct}%`;
  } else if (est === "pausado") {
    ui.prepararEstado.textContent = `Pausado (${pct}%)`;
  } else if (est === "erro") {
    ui.prepararEstado.classList.add("erro");
    ui.prepararEstado.textContent = g?.mensagem || "Falha ao preparar o livro.";
  } else if (pronto) {
    ui.prepararEstado.textContent = modo === "janela"
      ? "Pronto para ouvir (janela)"
      : "Pronto para ouvir";
  } else if (prontas > 0) {
    ui.prepararEstado.textContent = `Ainda não pronto (${pct}%)`;
  } else {
    ui.prepararEstado.textContent = "Ainda não preparado";
  }

  ui.prepararBarra.setAttribute("aria-valuenow", String(pct));
  ui.prepararBarraCheia.style.width = `${pct}%`;
  ui.prepararFrases.textContent = `${prontas} de ${total} frases`;
  ui.prepararEspaco.textContent = formatarEspaco(g?.bytes ?? 0);

  const tempoTxt = est === "gerando" ? formatarTempoPreparo(g?.segundos_restantes) : "";
  if (tempoTxt) {
    ui.prepararTempo.textContent = tempoTxt;
    ui.prepararTempo.hidden = false;
  } else {
    ui.prepararTempo.textContent = "";
    ui.prepararTempo.hidden = true;
  }

  if (est === "gerando") {
    ui.btnPrepararAcao.textContent = "Pausar";
    ui.btnPrepararAcao.hidden = false;
  } else if (est === "pausado") {
    ui.btnPrepararAcao.textContent = "Retomar";
    ui.btnPrepararAcao.hidden = false;
  } else if (est === "erro") {
    ui.btnPrepararAcao.textContent = "Tentar de novo";
    ui.btnPrepararAcao.hidden = false;
  } else if (pronto && modo !== "janela") {
    ui.btnPrepararAcao.hidden = true;
  } else if (pronto && modo === "janela") {
    ui.btnPrepararAcao.hidden = true;
  } else {
    ui.btnPrepararAcao.textContent = "Preparar";
    ui.btnPrepararAcao.hidden = false;
  }

  // Botão "Baixar capítulo (WAV)" ativo apenas quando o capítulo atual está completamente pronto
  const capIdx = estado.capRenderizado;
  const metaCap = estado.livroAtivo?.capitulos?.[capIdx];
  const totalCap = metaCap?.frases ?? 0;
  const prontasCap = g?.prontas_por_capitulo?.[capIdx] ?? 0;
  const capPronto = totalCap > 0 && prontasCap >= totalCap;
  ui.btnBaixarCapitulo.disabled = !capPronto;
  if (capPronto) {
    ui.prepararDicaCap.textContent = "Este capítulo completo já pode ser baixado em WAV.";
  } else if (totalCap > 0) {
    ui.prepararDicaCap.textContent = `Capítulo atual: ${prontasCap} de ${totalCap} frases prontas. Só é possível baixar capítulos completos.`;
  } else {
    ui.prepararDicaCap.textContent = "";
  }

  const temAudio = (g?.bytes ?? 0) > 0 || prontas > 0 || est !== null;
  ui.btnApagarAudio.hidden = !temAudio;
  atualizarEstadoBotaoTocar();
}

function atualizarBotaoAmostra() {
  if (amostraCarregando) {
    ui.btnAmostraVoz.textContent = "Carregando…";
    ui.btnAmostraVoz.setAttribute("aria-label", "Carregando amostra da voz");
    ui.btnAmostraVoz.disabled = true;
  } else if (amostraTocando) {
    ui.btnAmostraVoz.textContent = "Parar amostra";
    ui.btnAmostraVoz.setAttribute("aria-label", "Parar amostra da voz escolhida");
    ui.btnAmostraVoz.disabled = false;
  } else {
    ui.btnAmostraVoz.textContent = "Ouvir amostra";
    ui.btnAmostraVoz.setAttribute("aria-label", "Ouvir amostra da voz escolhida");
    ui.btnAmostraVoz.disabled = false;
  }
}

function pararAmostraVoz() {
  if (amostraAbort) {
    amostraAbort.abort();
    amostraAbort = null;
  }
  amostraAudio.pause();
  amostraAudio.removeAttribute("src");
  if (amostraBlobUrl) {
    URL.revokeObjectURL(amostraBlobUrl);
    amostraBlobUrl = null;
  }
  amostraCarregando = false;
  amostraTocando = false;
  ui.prepararAmostraErro.textContent = "";
  ui.prepararAmostraErro.hidden = true;
  atualizarBotaoAmostra();
}

amostraAudio.addEventListener("ended", () => {
  amostraTocando = false;
  atualizarBotaoAmostra();
});
amostraAudio.addEventListener("pause", () => {
  if (amostraTocando && amostraAudio.paused && !amostraAudio.ended) {
    amostraTocando = false;
    atualizarBotaoAmostra();
  }
});

async function alternarAmostraVoz() {
  if (amostraTocando || amostraCarregando) {
    pararAmostraVoz();
    return;
  }
  if (!prefs.voz) return;
  const vozPedido = prefs.voz;
  if (tocador.estado.tocando) {
    tocador.pausar();
  }
  ui.prepararAmostraErro.textContent = "";
  ui.prepararAmostraErro.hidden = true;
  amostraCarregando = true;
  atualizarBotaoAmostra();

  const ctrl = new AbortController();
  amostraAbort = ctrl;
  try {
    const p = new URLSearchParams({ voz: vozPedido });
    const resp = await fetch(`/api/vozes/amostra?${p}`, { signal: ctrl.signal });
    if (!resp.ok) {
      let msg = "Não foi possível carregar a amostra desta voz.";
      try {
        const d = await resp.json();
        if (d?.detail) msg = d.detail;
      } catch {}
      throw new Error(msg);
    }
    const blob = await resp.blob();
    if (ctrl.signal.aborted || prefs.voz !== vozPedido) return;
    if (amostraBlobUrl) URL.revokeObjectURL(amostraBlobUrl);
    amostraBlobUrl = URL.createObjectURL(blob);
    amostraAudio.src = amostraBlobUrl;
    amostraCarregando = false;
    await amostraAudio.play();
    if (ctrl.signal.aborted || prefs.voz !== vozPedido) {
      amostraAudio.pause();
      return;
    }
    amostraTocando = true;
    atualizarBotaoAmostra();
  } catch (err) {
    if (err?.name === "AbortError") return;
    amostraCarregando = false;
    amostraTocando = false;
    atualizarBotaoAmostra();
    ui.prepararAmostraErro.textContent = err?.message || "Erro ao reproduzir a amostra.";
    ui.prepararAmostraErro.hidden = false;
  } finally {
    if (amostraAbort === ctrl) amostraAbort = null;
  }
}

async function consultarGeracaoAtual() {
  const livro = estado.livroAtivo;
  if (!livro || !prefs.voz) return;
  const vozPedido = prefs.voz;
  const eraAntesPronto = Boolean(estado.geracao?.pronto);
  const eraGerando = estado.ultimoEstadoGeracao === "gerando";
  try {
    const p = new URLSearchParams({ voz: vozPedido });
    const resp = await fetch(`/api/livros/${encodeURIComponent(livro.id)}/geracao?${p}`);
    if (!resp.ok) {
      estado.geracaoCarregando = false;
      renderizarPainelPreparar();
      return;
    }
    const dados = await resp.json();
    if (!estado.livroAtivo || estado.livroAtivo.id !== livro.id || prefs.voz !== vozPedido) return;
    estado.geracao = dados;
    estado.geracaoCarregando = false;
    estado.ultimoEstadoGeracao = dados.estado || null;
    renderizarPainelPreparar();

    if (dados.pronto && !eraAntesPronto && eraGerando) {
      mostrarToast(
        dados.modo === "janela"
          ? "Janela pronta! Já pode ouvir."
          : "Livro pronto para ouvir!"
      );
    }

    if (estado.aguardandoTrecho) {
      if (dados.pronto) {
        tocador.retomarTrechoAguardando();
      } else if (dados.estado === "erro") {
        tocador.cancelarTrechoAguardando();
        ui.textoStatus.textContent = dados.mensagem || "Falha ao preparar este trecho.";
        ui.btnTentarNovamente.hidden = false;
        ui.bannerStatus.hidden = false;
      } else if (dados.estado === "pausado") {
        ui.textoTrecho.textContent = "Preparo pausado. Retome em “Preparar livro” para continuar este trecho.";
      } else {
        const pct = percentualGeracao(dados);
        ui.textoTrecho.textContent = `Preparando este trecho… (${pct}%)`;
      }
    }

    atualizarPollingGeracaoLeitor();
  } catch {
    estado.geracaoCarregando = false;
    renderizarPainelPreparar();
  }
}

async function acionarPrepararOuPausar() {
  const livro = estado.livroAtivo;
  if (!livro || !prefs.voz) return;
  const pausando = estado.geracao?.estado === "gerando";
  const url = pausando
    ? `/api/livros/${encodeURIComponent(livro.id)}/geracao/pausar`
    : `/api/livros/${encodeURIComponent(livro.id)}/geracao`;
  try {
    const resp = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ voz: prefs.voz }),
    });
    if (!resp.ok) {
      let msg = "Não foi possível atualizar o preparo.";
      try {
        const d = await resp.json();
        if (d?.detail) msg = d.detail;
      } catch {}
      mostrarToast(msg);
      return;
    }
    estado.geracao = await resp.json();
    estado.ultimoEstadoGeracao = estado.geracao?.estado || null;
    renderizarPainelPreparar();
    atualizarPollingGeracaoLeitor();
  } catch {
    mostrarToast("Erro de conexão ao atualizar o preparo.");
  }
}

function baixarCapituloAtualWav() {
  const livro = estado.livroAtivo;
  if (!livro || estado.capRenderizado < 0 || ui.btnBaixarCapitulo.disabled) return;
  const p = new URLSearchParams({ voz: prefs.voz });
  const url = `/api/livros/${encodeURIComponent(livro.id)}/audio/${estado.capRenderizado}.wav?${p}`;
  const a = document.createElement("a");
  a.href = url;
  a.download = "";
  document.body.appendChild(a);
  a.click();
  a.remove();
}

function pedirConfirmacaoApagarAudio() {
  if (!estado.livroAtivo) return;
  ui.textoConfirmarApagarAudio.textContent =
    `O áudio salvo com a voz ${nomeVozAtual()} será apagado. O livro continua na sua estante.`;
  ui.modalApagarAudio.showModal();
}

async function confirmarApagarAudio() {
  ui.modalApagarAudio.close();
  const livro = estado.livroAtivo;
  if (!livro || !prefs.voz) return;
  try {
    const p = new URLSearchParams({ voz: prefs.voz });
    const resp = await fetch(`/api/livros/${encodeURIComponent(livro.id)}/geracao?${p}`, {
      method: "DELETE",
    });
    if (!resp.ok) {
      mostrarToast("Não foi possível apagar o áudio.");
      return;
    }
    await consultarGeracaoAtual();
    mostrarToast("Áudio apagado.");
  } catch {
    mostrarToast("Erro ao apagar o áudio.");
  }
}

async function importarArquivos(fileList) {
  const arquivos = Array.from(fileList || []);
  if (!arquivos.length) return;
  for (const arq of arquivos) {
    const fd = new FormData();
    fd.append("arquivo", arq);
    try {
      const resp = await fetch("/api/livros", { method: "POST", body: fd });
      if (!resp.ok) {
        let msg = `Falha ao enviar ${arq.name}.`;
        try {
          const d = await resp.json();
          if (d?.detail) msg = d.detail;
        } catch {}
        mostrarToast(msg);
      }
    } catch {
      mostrarToast(`Erro de conexão ao enviar ${arq.name}.`);
    }
  }
  await carregarBiblioteca();
}

function pedirConfirmacaoExcluir(livro) {
  estado.livroParaExcluir = livro;
  ui.textoConfirmarExcluir.textContent = `O livro “${livro.titulo || "Sem título"}” e todo o áudio salvo dele serão removidos.`;
  ui.modalExcluir.showModal();
}

async function confirmarExcluir() {
  const livro = estado.livroParaExcluir;
  estado.livroParaExcluir = null;
  ui.modalExcluir.close();
  if (!livro) return;
  try {
    const resp = await fetch(`/api/livros/${encodeURIComponent(livro.id)}`, { method: "DELETE" });
    if (!resp.ok) {
      mostrarToast("Não foi possível excluir o livro.");
      return;
    }
    if (estado.livroAtivo && estado.livroAtivo.id === livro.id) {
      voltarParaBiblioteca();
    } else {
      await carregarBiblioteca();
    }
    mostrarToast("Livro excluído.");
  } catch {
    mostrarToast("Erro ao excluir o livro.");
  }
}

// Painéis laterais
function fecharPaineis(devolverFoco = false) {
  const focoAnterior = devolverFoco ? estado.ultimoBotaoPainel : null;
  estado.ultimoBotaoPainel = null;
  ui.painelSumario.hidden = true;
  ui.painelAparencia.hidden = true;
  ui.painelPreparar.hidden = true;
  ui.painelOpcoesMobile.hidden = true;
  ui.backdropPainel.hidden = true;
  ui.btnSumario.setAttribute("aria-expanded", "false");
  ui.btnAparencia.setAttribute("aria-expanded", "false");
  ui.btnPrepararLivro.setAttribute("aria-expanded", "false");
  ui.btnOpcoesMobile.setAttribute("aria-expanded", "false");
  atualizarPollingGeracaoLeitor();
  focoAnterior?.focus?.();
}

function abrirPainel(painel, botao) {
  const jaAberto = !painel.hidden;
  fecharPaineis();
  if (jaAberto) return;
  estado.ultimoBotaoPainel = botao || null;
  painel.hidden = false;
  ui.backdropPainel.hidden = false;
  botao?.setAttribute("aria-expanded", "true");
}

function atualizarSumario() {
  if (!estado.livroAtivo) return;
  renderizarSumario(
    ui.listaSumario,
    estado.livroAtivo.capitulos,
    estado.capRenderizado,
    ui.inputBuscaSumario.value,
    (capIdx) => {
      fecharPaineis();
      tocador.irPara(capIdx, 0, tocador.estado.tocando || true);
    }
  );
}

// Inicialização de vozes e formatos
async function carregarMetadados() {
  try {
    const [rForm, rVoz] = await Promise.all([fetch("/api/formatos"), fetch("/api/vozes")]);
    if (rForm.ok) estado.formatos = await rForm.json();
    if (rVoz.ok) estado.vozes = await rVoz.json();
  } catch {}

  const popularSelect = (sel) => {
    sel.textContent = "";
    const comEmocao = estado.vozes.filter((v) => v.motor === "chatterbox");
    const rapidas = estado.vozes.filter((v) => v.motor !== "chatterbox");
    for (const [rotulo, vozes] of [["Com emoção", comEmocao], ["Rápidas", rapidas]]) {
      if (!vozes.length) continue;
      const grupo = document.createElement("optgroup");
      grupo.label = rotulo;
      for (const v of vozes) {
        const opt = document.createElement("option");
        opt.value = v.id;
        opt.textContent = v.nome || v.id;
        opt.title = v.descricao || "";
        grupo.appendChild(opt);
      }
      sel.appendChild(grupo);
    }
  };
  popularSelect(ui.selectVoz);
  popularSelect(ui.selectVozMobile);

  let vozEscolhida = prefs.voz;
  if (!estado.vozes.some((v) => v.id === vozEscolhida)) {
    const padrao = estado.vozes.find((v) => v.padrao) || estado.vozes[0];
    vozEscolhida = padrao ? padrao.id : "";
  }
  prefs.voz = vozEscolhida;
  ui.selectVoz.value = vozEscolhida;
  ui.selectVozMobile.value = vozEscolhida;
  tocador.definirVoz(vozEscolhida);
  tocador.definirVelocidade(prefs.velocidade);
  tocador.definirVolume(prefs.volume);
}

// Eventos
ui.btnImportarArquivos.addEventListener("click", () => ui.inputArquivos.click());
ui.btnImportarVazia.addEventListener("click", () => ui.inputArquivos.click());
ui.inputArquivos.addEventListener("change", () => {
  importarArquivos(ui.inputArquivos.files);
  ui.inputArquivos.value = "";
});

const abrirModalColar = () => {
  ui.erroColarTexto.hidden = true;
  ui.modalColarTexto.showModal();
  ui.inputCorpoTexto.focus();
};
ui.btnColarTexto.addEventListener("click", abrirModalColar);
ui.btnColarVazia.addEventListener("click", abrirModalColar);
ui.btnFecharColar.addEventListener("click", () => ui.modalColarTexto.close());
ui.btnCancelarColar.addEventListener("click", () => ui.modalColarTexto.close());

ui.formColarTexto.addEventListener("submit", async (e) => {
  e.preventDefault();
  const titulo = ui.inputTituloTexto.value.trim() || "Texto colado";
  const texto = ui.inputCorpoTexto.value;
  if (!texto.trim()) {
    ui.erroColarTexto.textContent = "Cole algum texto antes de importar.";
    ui.erroColarTexto.hidden = false;
    return;
  }
  try {
    const resp = await fetch("/api/livros/texto", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ titulo, texto }),
    });
    if (!resp.ok) {
      let msg = "Não foi possível importar o texto.";
      try {
        const d = await resp.json();
        if (d?.detail) msg = d.detail;
      } catch {}
      ui.erroColarTexto.textContent = msg;
      ui.erroColarTexto.hidden = false;
      return;
    }
    ui.inputTituloTexto.value = "";
    ui.inputCorpoTexto.value = "";
    ui.modalColarTexto.close();
    await carregarBiblioteca();
  } catch {
    ui.erroColarTexto.textContent = "Erro de conexão ao enviar o texto.";
    ui.erroColarTexto.hidden = false;
  }
});

// Arrastar e soltar em toda a janela
let dragDepth = 0;
window.addEventListener("dragenter", (e) => {
  if (!e.dataTransfer?.types?.includes("Files")) return;
  e.preventDefault();
  dragDepth++;
  ui.overlayArrastar.hidden = false;
});
window.addEventListener("dragover", (e) => {
  if (!e.dataTransfer?.types?.includes("Files")) return;
  e.preventDefault();
});
window.addEventListener("dragleave", () => {
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) ui.overlayArrastar.hidden = true;
});
window.addEventListener("drop", (e) => {
  e.preventDefault();
  dragDepth = 0;
  ui.overlayArrastar.hidden = true;
  if (e.dataTransfer?.files?.length) {
    importarArquivos(e.dataTransfer.files);
  }
});

// Controles do leitor e tocador
ui.btnVoltar.addEventListener("click", voltarParaBiblioteca);
ui.btnTocarPausar.addEventListener("click", () => tocador.alternar());
ui.btnFraseAnterior.addEventListener("click", () => tocador.voltarFrase());
ui.btnFraseProxima.addEventListener("click", () => tocador.avancarFrase());
ui.btnCapAnterior.addEventListener("click", () => tocador.voltarCapitulo());
ui.btnCapProximo.addEventListener("click", () => tocador.avancarCapitulo());
ui.btnTentarNovamente.addEventListener("click", () => tocador.tentarNovamente());

ui.focoAnterior.addEventListener("click", () => tocador.voltarFrase(true));
ui.focoProxima.addEventListener("click", () => tocador.avancarFrase(true));

ui.btnModoFoco.addEventListener("click", () => {
  prefs.modo = prefs.modo === "foco" ? "pagina" : "foco";
  salvarPrefs(prefs);
  atualizarModoLeitura();
});

ui.btnSumario.addEventListener("click", () => {
  atualizarSumario();
  abrirPainel(ui.painelSumario, ui.btnSumario);
  if (!ui.painelSumario.hidden) ui.inputBuscaSumario.focus();
});
ui.btnFecharSumario.addEventListener("click", fecharPaineis);
ui.inputBuscaSumario.addEventListener("input", atualizarSumario);

ui.btnAparencia.addEventListener("click", () => abrirPainel(ui.painelAparencia, ui.btnAparencia));
ui.btnFecharAparencia.addEventListener("click", () => fecharPaineis(true));

ui.btnPrepararLivro.addEventListener("click", () => {
  abrirPainel(ui.painelPreparar, ui.btnPrepararLivro);
  if (!ui.painelPreparar.hidden) {
    renderizarPainelPreparar();
    consultarGeracaoAtual();
    atualizarPollingGeracaoLeitor();
    const alvoFoco = !ui.btnPrepararAcao.hidden ? ui.btnPrepararAcao : ui.btnFecharPreparar;
    alvoFoco.focus();
  }
});
ui.btnFecharPreparar.addEventListener("click", () => fecharPaineis(true));
ui.btnPrepararAcao.addEventListener("click", acionarPrepararOuPausar);
ui.btnAmostraVoz.addEventListener("click", alternarAmostraVoz);
ui.btnBaixarCapitulo.addEventListener("click", baixarCapituloAtualWav);
ui.btnApagarAudio.addEventListener("click", pedirConfirmacaoApagarAudio);
ui.btnCancelarApagarAudio.addEventListener("click", () => ui.modalApagarAudio.close());
ui.btnConfirmarApagarAudio.addEventListener("click", confirmarApagarAudio);

ui.btnOpcoesMobile.addEventListener("click", () => abrirPainel(ui.painelOpcoesMobile, ui.btnOpcoesMobile));
ui.btnFecharOpcoesMobile.addEventListener("click", () => fecharPaineis(true));
ui.backdropPainel.addEventListener("click", () => fecharPaineis(true));

ui.btnAtalhos.addEventListener("click", () => ui.modalAtalhos.showModal());
ui.btnAtalhosMobile.addEventListener("click", () => {
  fecharPaineis();
  ui.modalAtalhos.showModal();
});
ui.btnFecharAtalhos.addEventListener("click", () => ui.modalAtalhos.close());

ui.btnExcluirLeitor.addEventListener("click", () => {
  if (estado.livroAtivo) pedirConfirmacaoExcluir(estado.livroAtivo);
});
ui.btnExcluirMobile.addEventListener("click", () => {
  fecharPaineis();
  if (estado.livroAtivo) pedirConfirmacaoExcluir(estado.livroAtivo);
});
ui.btnCancelarExcluir.addEventListener("click", () => {
  estado.livroParaExcluir = null;
  ui.modalExcluir.close();
});
ui.btnConfirmarExcluir.addEventListener("click", confirmarExcluir);

// Aparência
document.querySelectorAll(".opcao-chip[data-tema]").forEach((btn) => {
  btn.addEventListener("click", () => {
    prefs.tema = btn.dataset.tema;
    salvarPrefs(prefs);
    aplicarPrefsNaTela();
    if (estado.livroAtivo) aplicarCorLivro(estado.livroAtivo.cor);
  });
});

ui.selectFonte.addEventListener("change", () => {
  prefs.fonte = ui.selectFonte.value;
  salvarPrefs(prefs);
  aplicarPrefsNaTela();
});
ui.inputTamanho.addEventListener("input", () => {
  prefs.tamanho = Number(ui.inputTamanho.value);
  salvarPrefs(prefs);
  aplicarPrefsNaTela();
});
ui.inputEntrelinha.addEventListener("input", () => {
  prefs.entrelinha = Number(ui.inputEntrelinha.value);
  salvarPrefs(prefs);
  aplicarPrefsNaTela();
});
ui.inputLargura.addEventListener("input", () => {
  prefs.largura = Number(ui.inputLargura.value);
  salvarPrefs(prefs);
  aplicarPrefsNaTela();
});
ui.checkDestacarPalavra.addEventListener("change", () => {
  prefs.destacarPalavra = ui.checkDestacarPalavra.checked;
  salvarPrefs(prefs);
  if (!prefs.destacarPalavra) {
    const info = estado.mapaFrases.get(estado.fraseDestacada);
    if (info) aplicarDestaquePalavra(info.el, info, 0, false);
  }
});

// Controles de áudio sincronizados desktop + mobile
const aoMudarVoz = (val) => {
  prefs.voz = val;
  salvarPrefs(prefs);
  ui.selectVoz.value = val;
  ui.selectVozMobile.value = val;
  pararAmostraVoz();
  tocador.definirVoz(val);
  if (estado.livroAtivo) {
    estado.geracao = null;
    estado.geracaoCarregando = true;
    estado.aguardandoTrecho = null;
    estado.ultimoEstadoGeracao = null;
    ui.bannerTrecho.hidden = true;
    renderizarPainelPreparar();
    consultarGeracaoAtual().then(() => {
      const g = estado.geracao;
      if (vozLenta() && g && !g.pronto && g.estado !== "gerando") {
        mostrarToast("Esta voz é lenta. Use “Preparar livro” e ouça sem pausas depois.");
      }
    });
  } else if (!ui.telaBiblioteca.hidden) {
    carregarBiblioteca();
  }
};
ui.selectVoz.addEventListener("change", () => aoMudarVoz(ui.selectVoz.value));
ui.selectVozMobile.addEventListener("change", () => aoMudarVoz(ui.selectVozMobile.value));

ui.btnVelMenos.addEventListener("click", () => tocador.definirVelocidade(prefs.velocidade - 0.1));
ui.btnVelMais.addEventListener("click", () => tocador.definirVelocidade(prefs.velocidade + 0.1));
ui.inputVelocidadeMobile.addEventListener("input", () => tocador.definirVelocidade(Number(ui.inputVelocidadeMobile.value)));

ui.selectTimer.addEventListener("change", () => tocador.definirTimer(ui.selectTimer.value));
ui.selectTimerMobile.addEventListener("change", () => tocador.definirTimer(ui.selectTimerMobile.value));

ui.inputVolume.addEventListener("input", () => tocador.definirVolume(Number(ui.inputVolume.value)));
ui.inputVolumeMobile.addEventListener("input", () => tocador.definirVolume(Number(ui.inputVolumeMobile.value)));

// Detecção de rolagem manual no modo Página (somente dentro de #area-leitura)
ui.areaLeitura.addEventListener("scroll", () => {
  if (ui.telaLeitor.hidden || prefs.modo === "foco") return;
  if (Date.now() < estado.rolagemAutoAte) return;
  if (!estado.rolagemManual) {
    estado.rolagemManual = true;
    ui.btnVoltarLeitura.hidden = false;
  }
}, { passive: true });

ui.btnVoltarLeitura.addEventListener("click", () => {
  estado.rolagemManual = false;
  ui.btnVoltarLeitura.hidden = true;
  const info = estado.mapaFrases.get(estado.fraseDestacada);
  if (info?.el) {
    rolarParaFrase(info.el, false);
  }
});

// Ao redimensionar ou girar a tela, recentraliza a frase atual
let resizeTimer = null;
window.addEventListener("resize", () => {
  if (ui.telaLeitor.hidden || prefs.modo === "foco") return;
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    const info = estado.mapaFrases.get(estado.fraseDestacada);
    if (info?.el && !estado.rolagemManual) {
      rolarParaFrase(info.el, true);
    }
  }, 80);
});

// Atalhos de teclado
window.addEventListener("keydown", (e) => {
  const tag = e.target?.tagName?.toLowerCase();
  const emCampo = tag === "input" || tag === "textarea" || tag === "select" || e.target?.isContentEditable;
  if (emCampo) return;

  if (e.key === "Escape") {
    if (ui.modalAtalhos.open) { ui.modalAtalhos.close(); return; }
    if (ui.modalApagarAudio.open) { ui.modalApagarAudio.close(); return; }
    if (ui.modalExcluir.open) { ui.modalExcluir.close(); return; }
    if (ui.modalColarTexto.open) { ui.modalColarTexto.close(); return; }
    if (
      !ui.painelSumario.hidden
      || !ui.painelAparencia.hidden
      || !ui.painelPreparar.hidden
      || !ui.painelOpcoesMobile.hidden
    ) {
      fecharPaineis(true);
      return;
    }
    if (!ui.telaLeitor.hidden) {
      voltarParaBiblioteca();
    }
    return;
  }

  if (e.key === "?") {
    e.preventDefault();
    ui.modalAtalhos.showModal();
    return;
  }

  if (ui.telaLeitor.hidden) return;

  if (e.key === " " || e.code === "Space") {
    // Não quebrar espaço em botões/links
    if (tag === "button" || tag === "a") return;
    e.preventDefault();
    tocador.alternar();
    return;
  }

  if (e.key === "ArrowRight") {
    if (e.target === ui.ondaCanvas) return;
    e.preventDefault();
    if (e.shiftKey) tocador.avancarCapitulo();
    else tocador.avancarFrase();
  } else if (e.key === "ArrowLeft") {
    if (e.target === ui.ondaCanvas) return;
    e.preventDefault();
    if (e.shiftKey) tocador.voltarCapitulo();
    else tocador.voltarFrase();
  } else if (e.key === "+" || e.key === "=") {
    e.preventDefault();
    tocador.definirVelocidade(prefs.velocidade + 0.1);
  } else if (e.key === "-" || e.key === "_") {
    e.preventDefault();
    tocador.definirVelocidade(prefs.velocidade - 0.1);
  } else if (e.key === "f" || e.key === "F") {
    e.preventDefault();
    prefs.modo = prefs.modo === "foco" ? "pagina" : "foco";
    salvarPrefs(prefs);
    atualizarModoLeitura();
  } else if (e.key === "s" || e.key === "S") {
    e.preventDefault();
    atualizarSumario();
    abrirPainel(ui.painelSumario, ui.btnSumario);
    if (!ui.painelSumario.hidden) ui.inputBuscaSumario.focus();
  }
});

// Persistência de progresso ao esconder/fechar a aba
window.addEventListener("pagehide", () => enviarProgressoAgora(true));
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "hidden") {
    enviarProgressoAgora(true);
  }
});

// Roteamento por hash
window.addEventListener("hashchange", () => {
  const m = window.location.hash.match(/^#\/livro\/([^/]+)$/);
  if (m) {
    const id = decodeURIComponent(m[1]);
    if (!estado.livroAtivo || estado.livroAtivo.id !== id) {
      abrirLivro(id, false);
    }
  } else if (!ui.telaLeitor.hidden) {
    voltarParaBiblioteca();
  }
});

async function iniciar() {
  aplicarPrefsNaTela();
  await carregarMetadados();
  await carregarBiblioteca();
  const m = window.location.hash.match(/^#\/livro\/([^/]+)$/);
  if (m) {
    await abrirLivro(decodeURIComponent(m[1]), false);
  }
}

iniciar();
