/**
 * Motor de áudio do Narrador.
 * - Token de sessão por comando para descartar respostas obsoletas.
 * - AbortController para cancelar buscas em andamento.
 * - Pré-busca das próximas 3 frases como blobs (inclusive no próximo capítulo).
 * - Destaque sincronizado com o áudio que realmente está tocando.
 * - Tentativa extra em caso de falha antes de exibir erro com "Tentar de novo".
 */

const TAMANHO_PREFETCH = 3;

export class Tocador {
  constructor(callbacks = {}) {
    this.cb = callbacks;
    this.audio = new Audio();
    this.audio.preload = "auto";
    this._aplicarPreservesPitch();

    this.livro = null;
    this.voz = "";
    this.velocidade = 1.0;
    this.volume = 1.0;
    this.timerModo = "0";
    this._timerId = null;

    this._token = 0;
    this._abortAtual = null;
    this._abortPrefetch = new Map();
    this._cacheBlobs = new Map(); // chave "cap:frase" -> { blobUrl, cap, frase }
    this._capCache = new Map(); // capIndex -> dados do capítulo

    this._capituloAlvo = 0;
    this._fraseAlvo = 0;
    this._capituloAtual = 0;
    this._fraseAtual = 0;
    this._audioCapitulo = null;
    this._audioFrase = null;
    this._tocando = false;
    this._carregando = false;
    this._erroAtivo = null;
    this._recarregarAoTocar = false;
    this._urlEmUso = null;
    this._podeTocar = false;
    this._trechoAguardando = null; // { cap, frase } quando o servidor devolve 409

    this.audio.volume = this.volume;
    this.audio.playbackRate = this.velocidade;

    this._ligarEventosAudio();
    this._ligarMediaSession();
  }

  _aplicarPreservesPitch() {
    if ("preservesPitch" in this.audio) this.audio.preservesPitch = true;
    if ("mozPreservesPitch" in this.audio) this.audio.mozPreservesPitch = true;
    if ("webkitPreservesPitch" in this.audio) this.audio.webkitPreservesPitch = true;
  }

  /** Lendo ou prestes a ler: durante a carga a intenção continua sendo tocar. */
  get _ativo() {
    return this._tocando || this._carregando;
  }

  /** Posição de onde "próxima" e "anterior" partem: durante a carga, é o destino pedido. */
  get _base() {
    return this._carregando
      ? { cap: this._capituloAlvo, frase: this._fraseAlvo }
      : { cap: this._capituloAtual, frase: this._fraseAtual };
  }

  _chave(cap, frase) {
    return `${cap}:${frase}`;
  }

  get estado() {
    return {
      capitulo: this._capituloAtual,
      frase: this._fraseAtual,
      tocando: this._tocando,
      carregando: this._carregando,
      audioCapitulo: this._audioCapitulo,
      audioFrase: this._audioFrase,
      podeTocar: this._podeTocar,
      aguardandoTrecho: Boolean(this._trechoAguardando),
    };
  }

  definirPodeTocar(sim) {
    const novo = Boolean(sim);
    if (this._podeTocar === novo) return;
    this._podeTocar = novo;
    this.cb.onEstado?.(this.estado);
  }

  definirLivro(livro, capInicial = 0, fraseInicial = 0) {
    this.parar(false);
    this.limparCaches();
    this.livro = livro;
    this._capituloAtual = capInicial;
    this._fraseAtual = fraseInicial;
    this._capituloAlvo = capInicial;
    this._fraseAlvo = fraseInicial;
    this._audioCapitulo = null;
    this._audioFrase = null;
    this._erroAtivo = null;
    this._podeTocar = false;
    this._trechoAguardando = null;
    this.cb.onAguardandoTrecho?.(null);
    this._atualizarMediaSession();
    this.cb.onEstado?.(this.estado);
  }

  registrarCapitulo(dadosCap) {
    if (!dadosCap) return;
    this._capCache.set(dadosCap.indice, dadosCap);
  }

  obterCapituloCache(indice) {
    return this._capCache.get(indice) || null;
  }

  async _garantirCapitulo(capIndice) {
    if (!this.livro) return null;
    if (this._capCache.has(capIndice)) return this._capCache.get(capIndice);
    const meta = this.livro.capitulos?.find((c) => c.indice === capIndice);
    if (!meta) return null;
    try {
      const resp = await fetch(`/api/livros/${encodeURIComponent(this.livro.id)}/capitulos/${capIndice}`);
      if (!resp.ok) return null;
      const dados = await resp.json();
      this._capCache.set(capIndice, dados);
      return dados;
    } catch {
      return null;
    }
  }

  definirVoz(vozId) {
    if (!vozId || vozId === this.voz) return;
    this.voz = vozId;
    this._trechoAguardando = null;
    this._erroAtivo = null;
    this._limparCacheBlobs();
    this._recarregarAoTocar = true; // o áudio pausado ainda é da voz anterior
    this.cb.onAguardandoTrecho?.(null);
    this.cb.onErro?.(null);
    if (this._tocando || this._carregando) {
      this.pausar();
    }
    this._podeTocar = false;
    this.cb.onEstado?.(this.estado);
  }

  definirVelocidade(val) {
    const v = Math.min(3.0, Math.max(0.5, Math.round(val * 10) / 10));
    this.velocidade = v;
    this.audio.playbackRate = v;
    this._aplicarPreservesPitch();
    this.cb.onVelocidade?.(v);
  }

  definirVolume(val) {
    const v = Math.min(1.0, Math.max(0.0, Number(val)));
    this.volume = v;
    this.audio.volume = v;
    this.cb.onVolume?.(v);
  }

  definirTimer(modo) {
    this.timerModo = String(modo || "0");
    if (this._timerId) {
      clearTimeout(this._timerId);
      this._timerId = null;
    }
    const minutos = Number(this.timerModo);
    if (minutos > 0) {
      this._timerId = setTimeout(() => {
        this._timerId = null;
        this.timerModo = "0";
        this.pausar();
        this.cb.onAviso?.("Timer encerrado. Leitura pausada.");
        this.cb.onTimer?.("0");
      }, minutos * 60 * 1000);
    }
    this.cb.onTimer?.(this.timerModo);
  }

  limparCaches() {
    this._limparCacheBlobs();
    this._capCache.clear();
  }

  _limparCacheBlobs() {
    for (const ctrl of this._abortPrefetch.values()) {
      ctrl.abort();
    }
    this._abortPrefetch.clear();
    for (const item of this._cacheBlobs.values()) {
      if (item.blobUrl !== this._urlEmUso) {
        URL.revokeObjectURL(item.blobUrl);
      }
    }
    this._cacheBlobs.clear();
  }

  _liberarBlobSeNaoUsado(chave) {
    const item = this._cacheBlobs.get(chave);
    if (!item) return;
    if (item.blobUrl !== this._urlEmUso) {
      URL.revokeObjectURL(item.blobUrl);
    }
    this._cacheBlobs.delete(chave);
  }

  _urlAudio(cap, frase) {
    const p = new URLSearchParams();
    if (this.voz) p.set("voz", this.voz);
    const q = p.size ? `?${p}` : "";
    return `/api/livros/${encodeURIComponent(this.livro.id)}/audio/${cap}/${frase}${q}`;
  }

  _cancelarBuscaAtual() {
    if (this._abortAtual) {
      this._abortAtual.abort();
      this._abortAtual = null;
    }
  }

  async _buscarBlob(cap, frase, signal) {
    const chave = this._chave(cap, frase);
    const existente = this._cacheBlobs.get(chave);
    if (existente) return existente.blobUrl;

    const resp = await fetch(this._urlAudio(cap, frase), { signal });
    if (!resp.ok) {
      let detalhe = `Não foi possível carregar o áudio (erro ${resp.status}).`;
      try {
        const dados = await resp.json();
        if (dados?.detail) detalhe = dados.detail;
      } catch {}
      const erro = new Error(detalhe);
      erro.status = resp.status;
      throw erro;
    }
    const blob = await resp.blob();
    const blobUrl = URL.createObjectURL(blob);
    this._cacheBlobs.set(chave, { blobUrl, cap, frase });
    return blobUrl;
  }

  async _calcularProximas(cap, frase, quantidade) {
    const lista = [];
    let c = cap;
    let f = frase;
    const totalCaps = this.livro?.capitulos?.length || 0;
    while (lista.length < quantidade && c < totalCaps) {
      const meta = this.livro.capitulos[c];
      const totalFrases = meta?.frases ?? 0;
      f += 1;
      if (f < totalFrases) {
        lista.push({ cap: c, frase: f });
      } else {
        c += 1;
        f = -1;
      }
    }
    return lista;
  }

  async _prefetchProximas(cap, frase, token) {
    if (!this.livro || token !== this._token) return;
    const proximas = await this._calcularProximas(cap, frase, TAMANHO_PREFETCH);
    if (token !== this._token) return;

    const chavesManter = new Set([this._chave(cap, frase)]);
    for (const p of proximas) {
      chavesManter.add(this._chave(p.cap, p.frase));
    }

    // Libera blobs antigos que não são mais necessários
    for (const chave of Array.from(this._cacheBlobs.keys())) {
      if (!chavesManter.has(chave)) {
        this._liberarBlobSeNaoUsado(chave);
      }
    }
    // Cancela prefetches que ficaram para trás
    for (const [chave, ctrl] of Array.from(this._abortPrefetch.entries())) {
      if (!chavesManter.has(chave)) {
        ctrl.abort();
        this._abortPrefetch.delete(chave);
      }
    }

    for (const p of proximas) {
      const chave = this._chave(p.cap, p.frase);
      if (this._cacheBlobs.has(chave) || this._abortPrefetch.has(chave)) continue;
      // Pré-carrega metadados do próximo capítulo se necessário
      if (p.cap !== cap && !this._capCache.has(p.cap)) {
        this._garantirCapitulo(p.cap);
      }
      const ctrl = new AbortController();
      this._abortPrefetch.set(chave, ctrl);
      this._buscarBlob(p.cap, p.frase, ctrl.signal)
        .catch(() => {})
        .finally(() => {
          if (this._abortPrefetch.get(chave) === ctrl) {
            this._abortPrefetch.delete(chave);
          }
        });
    }
  }

  retomarTrechoAguardando() {
    if (!this._trechoAguardando || !this._podeTocar) return false;
    const { cap, frase } = this._trechoAguardando;
    this._trechoAguardando = null;
    this.cb.onAguardandoTrecho?.(null);
    this.irPara(cap, frase, true);
    return true;
  }

  cancelarTrechoAguardando() {
    if (!this._trechoAguardando) return;
    this._trechoAguardando = null;
    this.cb.onAguardandoTrecho?.(null);
    this.cb.onEstado?.(this.estado);
  }

  async irPara(cap, frase, tocar = true) {
    if (!this.livro) return;
    const totalCaps = this.livro.capitulos?.length || 0;
    if (cap < 0 || cap >= totalCaps) return;
    const metaCap = this.livro.capitulos[cap];
    const maxFrase = Math.max(0, (metaCap?.frases || 1) - 1);
    const fraseSegura = Math.max(0, Math.min(frase, maxFrase));

    const token = ++this._token;
    this._cancelarBuscaAtual();
    this._erroAtivo = null;
    this._trechoAguardando = null;
    this.cb.onErro?.(null);
    this.cb.onAguardandoTrecho?.(null);

    this._capituloAlvo = cap;
    this._fraseAlvo = fraseSegura;

    const deveTocar = Boolean(tocar && this._podeTocar);
    if (tocar && !this._podeTocar) {
      this.cb.onBloqueado?.();
    }

    if (!deveTocar) {
      this.audio.pause();
      this._tocando = false;
      this._carregando = false;
      this._capituloAtual = cap;
      this._fraseAtual = fraseSegura;
      this.cb.onPreparando?.(false);
      await this._garantirCapitulo(cap);
      if (token !== this._token) return;
      this.cb.onFraseAtiva?.(cap, fraseSegura, false);
      this.cb.onEstado?.(this.estado);
      return;
    }

    this._carregando = true;
    this._tocando = false;
    this.audio.pause(); // o áudio anterior cala assim que outro é pedido
    this.cb.onPreparando?.(true);
    this.cb.onEstado?.(this.estado);

    // Garante que o capítulo existe em memória para renderização imediata
    if (cap !== this._capituloAtual || !this._capCache.has(cap)) {
      await this._garantirCapitulo(cap);
      if (token !== this._token) return;
    }

    const ctrl = new AbortController();
    this._abortAtual = ctrl;

    let blobUrl = null;
    let ultimoErro = null;

    // Tenta até 2 vezes (1 tentativa + 1 retry), exceto em 409 (trecho ainda não pronto/apagado)
    for (let tentativa = 0; tentativa < 2; tentativa++) {
      if (token !== this._token) return;
      try {
        blobUrl = await this._buscarBlob(cap, fraseSegura, ctrl.signal);
        ultimoErro = null;
        break;
      } catch (err) {
        if (err?.name === "AbortError" || token !== this._token) return;
        ultimoErro = err;
        this._liberarBlobSeNaoUsado(this._chave(cap, fraseSegura));
        if (err?.status === 409) {
          break;
        }
      }
    }

    if (token !== this._token) return;
    this._abortAtual = null;

    if (ultimoErro?.status === 409) {
      this._carregando = false;
      this._tocando = false;
      this._capituloAtual = cap;
      this._fraseAtual = fraseSegura;
      this._trechoAguardando = { cap, frase: fraseSegura };
      this.cb.onPreparando?.(false);
      this.cb.onErro?.(null);
      this.cb.onFraseAtiva?.(cap, fraseSegura, false);
      this.cb.onAguardandoTrecho?.({ cap, frase: fraseSegura });
      this.cb.onEstado?.(this.estado);
      return;
    }

    if (ultimoErro || !blobUrl) {
      this._carregando = false;
      this._tocando = false;
      this._erroAtivo = { cap, frase: fraseSegura, msg: ultimoErro?.message || "Erro ao carregar o áudio." };
      this.cb.onPreparando?.(false);
      this.cb.onErro?.(this._erroAtivo.msg);
      this.cb.onEstado?.(this.estado);
      return;
    }

    // Troca o src e inicia a reprodução
    const urlAnterior = this._urlEmUso;
    this._urlEmUso = blobUrl;

    this.audio.src = blobUrl;
    this._recarregarAoTocar = false;
    this.audio.playbackRate = this.velocidade;
    this._aplicarPreservesPitch();

    try {
      await this.audio.play();
    } catch (err) {
      if (token !== this._token) return;
      this._carregando = false;
      this._tocando = false;
      this._erroAtivo = { cap, frase: fraseSegura, msg: "O navegador bloqueou a reprodução. Clique em Ouvir para continuar." };
      this.cb.onPreparando?.(false);
      this.cb.onErro?.(this._erroAtivo.msg);
      this.cb.onEstado?.(this.estado);
      return;
    }

    if (token !== this._token) {
      this.audio.pause();
      return;
    }

    // Libera o blob anterior se não estiver no cache de pré-busca
    if (urlAnterior && urlAnterior !== blobUrl) {
      let aindaNoCache = false;
      for (const item of this._cacheBlobs.values()) {
        if (item.blobUrl === urlAnterior) {
          aindaNoCache = true;
          break;
        }
      }
      if (!aindaNoCache) URL.revokeObjectURL(urlAnterior);
    }

    // Agora o áudio desta frase realmente está tocando -> atualiza áudio e destaque juntos!
    this._audioCapitulo = cap;
    this._audioFrase = fraseSegura;
    this._capituloAtual = cap;
    this._fraseAtual = fraseSegura;
    this._carregando = false;
    this._tocando = true;
    this.cb.onPreparando?.(false);
    this.cb.onErro?.(null);
    this.cb.onFraseAtiva?.(cap, fraseSegura, true);
    this.cb.onEstado?.(this.estado);
    this._atualizarMediaSession();
    this._prefetchProximas(cap, fraseSegura, token);
  }

  tentarNovamente() {
    if (this._erroAtivo) {
      this.irPara(this._erroAtivo.cap, this._erroAtivo.frase, true);
    } else {
      this.irPara(this._capituloAlvo, this._fraseAlvo, true);
    }
  }

  alternar() {
    if (!this.livro) return;
    if (this._ativo) {
      this.pausar();
    } else if (!this._podeTocar) {
      this.cb.onBloqueado?.();
    } else if (
      !this._recarregarAoTocar &&
      this._audioCapitulo === this._capituloAtual &&
      this._audioFrase === this._fraseAtual &&
      this._urlEmUso &&
      !this.audio.ended
    ) {
      const token = ++this._token;
      this.audio.playbackRate = this.velocidade;
      this._aplicarPreservesPitch();
      this.audio.play().then(() => {
        if (token !== this._token) return;
        this._tocando = true;
        this._carregando = false;
        this.cb.onErro?.(null);
        this.cb.onEstado?.(this.estado);
        this._atualizarMediaSession();
      }).catch(() => {
        if (token !== this._token) return;
        this.irPara(this._capituloAtual, this._fraseAtual, true);
      });
    } else {
      this.irPara(this._capituloAtual, this._fraseAtual, true);
    }
  }

  pausar() {
    if (this._carregando) {
      // Pausou antes de o áudio chegar: fica parado na frase pedida
      this.irPara(this._capituloAlvo, this._fraseAlvo, false);
      return;
    }
    this._token += 1;
    this._cancelarBuscaAtual();
    this.audio.pause();
    this._tocando = false;
    this._carregando = false;
    this._trechoAguardando = null;
    this.cb.onPreparando?.(false);
    this.cb.onAguardandoTrecho?.(null);
    this.cb.onEstado?.(this.estado);
    this._atualizarMediaSession();
  }

  parar(notificar = true) {
    this._token += 1;
    this._cancelarBuscaAtual();
    this.audio.pause();
    this.audio.removeAttribute("src");
    this.audio.load();
    this._tocando = false;
    this._carregando = false;
    this._audioCapitulo = null;
    this._audioFrase = null;
    this._trechoAguardando = null;
    if (this._urlEmUso) {
      URL.revokeObjectURL(this._urlEmUso);
      this._urlEmUso = null;
    }
    this.cb.onAguardandoTrecho?.(null);
    if (notificar) {
      this.cb.onPreparando?.(false);
      this.cb.onEstado?.(this.estado);
    }
  }

  async avancarFrase(tocar = this._ativo) {
    if (!this.livro) return;
    const { cap, frase } = this._base;
    const totalCaps = this.livro.capitulos?.length || 0;
    const meta = this.livro.capitulos?.[cap];
    if (!meta) return;
    if (frase + 1 < meta.frases) {
      await this.irPara(cap, frase + 1, tocar);
    } else if (cap + 1 < totalCaps) {
      if (this.timerModo === "fim_capitulo") {
        this.timerModo = "0";
        this.pausar();
        this.cb.onTimer?.("0");
        this.cb.onAviso?.("Fim do capítulo. Leitura pausada pelo timer.");
        return;
      }
      await this.irPara(cap + 1, 0, tocar);
    } else {
      this.pausar();
      this.cb.onAviso?.("Fim do livro.");
    }
  }

  async voltarFrase(tocar = this._ativo) {
    if (!this.livro) return;
    const { cap, frase } = this._base;
    if (frase > 0) {
      await this.irPara(cap, frase - 1, tocar);
    } else if (cap > 0) {
      const capAnterior = this.livro.capitulos[cap - 1];
      const ultima = Math.max(0, (capAnterior?.frases || 1) - 1);
      await this.irPara(cap - 1, ultima, tocar);
    }
  }

  async avancarCapitulo(tocar = this._ativo) {
    if (!this.livro) return;
    const { cap, frase } = this._base;
    const totalCaps = this.livro.capitulos?.length || 0;
    if (cap + 1 < totalCaps) {
      await this.irPara(cap + 1, 0, tocar);
    }
  }

  async voltarCapitulo(tocar = this._ativo) {
    if (!this.livro) return;
    const { cap, frase } = this._base;
    if (cap > 0) {
      await this.irPara(cap - 1, 0, tocar);
    } else {
      await this.irPara(0, 0, tocar);
    }
  }

  _ligarEventosAudio() {
    this.audio.addEventListener("ended", () => {
      if (!this._tocando) return;
      // Libera o blob da frase que terminou
      this._liberarBlobSeNaoUsado(this._chave(this._audioCapitulo, this._audioFrase));
      this.avancarFrase(true);
    });

    this.audio.addEventListener("timeupdate", () => {
      if (!this._tocando) return;
      const dur = this.audio.duration;
      const pos = this.audio.currentTime;
      if (Number.isFinite(dur) && dur > 0) {
        this.cb.onProgressoAudio?.(pos / dur, pos, dur);
      }
    });

    this.audio.addEventListener("pause", () => {
      if (this._tocando && this.audio.paused && !this.audio.ended) {
        this._tocando = false;
        this.cb.onEstado?.(this.estado);
      }
    });
  }

  _ligarMediaSession() {
    if (!("mediaSession" in navigator)) return;
    try {
      navigator.mediaSession.setActionHandler("play", () => this.alternar());
      navigator.mediaSession.setActionHandler("pause", () => this.pausar());
      navigator.mediaSession.setActionHandler("previoustrack", () => this.voltarFrase(true));
      navigator.mediaSession.setActionHandler("nexttrack", () => this.avancarFrase(true));
    } catch {}
  }

  _atualizarMediaSession() {
    if (!("mediaSession" in navigator) || !this.livro) return;
    try {
      const capMeta = this.livro.capitulos?.[this._capituloAtual];
      navigator.mediaSession.metadata = new MediaMetadata({
        title: capMeta?.titulo || this.livro.titulo,
        artist: this.livro.autor || "Narrador",
        album: this.livro.titulo,
      });
      navigator.mediaSession.playbackState = this._tocando ? "playing" : "paused";
    } catch {}
  }
}
