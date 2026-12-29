/**
 * Renderização do leitor (modos Página e Foco), destaque de palavra e
 * barra de onda sonora do capítulo (suporta 1500+ frases em <canvas>).
 */

export class OndaCapitulo {
  constructor(canvas, tooltip, aoSelecionar) {
    this.canvas = canvas;
    this.tooltip = tooltip;
    this.aoSelecionar = aoSelecionar;
    this.ctx = canvas.getContext("2d");

    this.frases = [];
    this.atual = 0;
    this.tocando = false;
    this.hoverIdx = -1;
    this.arrastando = false;
    this.largura = 1;
    this.altura = 36;
    this.rafId = null;
    this.corCheia = "#FFFFFF";
    this.corTrilha = "rgba(255,255,255,0.34)";
    this.reduzMovimento = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches || false;

    this._ro = new ResizeObserver(() => this._redimensionar());
    this._ro.observe(this.canvas);
    this._ligarEventos();
    this._redimensionar();
  }

  definirCores(corCheia, corTrilha) {
    this.corCheia = corCheia;
    this.corTrilha = corTrilha;
    this.desenhar();
  }

  definirFrases(frases) {
    this.frases = Array.isArray(frases) ? frases : [];
    const total = Math.max(1, this.frases.length);
    this.canvas.setAttribute("aria-valuemax", String(total));
    this.atualizarAria();
    this.desenhar();
  }

  definirEstado(atual, tocando) {
    this.atual = Math.max(0, Math.min(atual, Math.max(0, this.frases.length - 1)));
    const mudouTocando = this.tocando !== tocando;
    this.tocando = tocando;
    this.atualizarAria();
    if (mudouTocando) {
      if (this.tocando && !this.reduzMovimento) {
        this._iniciarAnimacao();
      } else {
        this._pararAnimacao();
      }
    }
    this.desenhar();
  }

  atualizarAria() {
    const total = this.frases.length;
    if (total === 0) {
      this.canvas.setAttribute("aria-valuenow", "1");
      this.canvas.setAttribute("aria-valuetext", "Sem frases");
      return;
    }
    const f = this.frases[this.atual];
    const trecho = f ? f.texto.slice(0, 48) : "";
    this.canvas.setAttribute("aria-valuenow", String(this.atual + 1));
    this.canvas.setAttribute("aria-valuetext", `Frase ${this.atual + 1} de ${total}: ${trecho}`);
  }

  _redimensionar() {
    const rect = this.canvas.getBoundingClientRect();
    const dpr = window.devicePixelRatio || 1;
    this.largura = Math.max(1, rect.width);
    this.altura = Math.max(24, rect.height || 36);
    this.canvas.width = Math.round(this.largura * dpr);
    this.canvas.height = Math.round(this.altura * dpr);
    this.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    this.desenhar();
  }

  _iniciarAnimacao() {
    if (this.rafId) return;
    const loop = () => {
      if (!this.tocando || this.reduzMovimento) {
        this.rafId = null;
        return;
      }
      this.desenhar(performance.now());
      this.rafId = requestAnimationFrame(loop);
    };
    this.rafId = requestAnimationFrame(loop);
  }

  _pararAnimacao() {
    if (this.rafId) {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
  }

  _indiceNoX(clientX) {
    const rect = this.canvas.getBoundingClientRect();
    const rel = Math.max(0, Math.min(1, (clientX - rect.left) / Math.max(1, rect.width)));
    const total = this.frases.length;
    if (total <= 1) return 0;
    return Math.min(total - 1, Math.floor(rel * total));
  }

  _mostrarTooltip(idx, clientX) {
    if (idx < 0 || idx >= this.frases.length) {
      this.tooltip.hidden = true;
      return;
    }
    const f = this.frases[idx];
    const inicio = f.texto.length > 68 ? `${f.texto.slice(0, 68)}…` : f.texto;
    this.tooltip.textContent = `${idx + 1}. ${inicio}`;
    const rect = this.canvas.getBoundingClientRect();
    const x = Math.max(80, Math.min(rect.width - 80, clientX - rect.left));
    this.tooltip.style.left = `${x}px`;
    this.tooltip.hidden = false;
  }

  _ligarEventos() {
    this.canvas.addEventListener("pointerdown", (e) => {
      if (!this.frases.length) return;
      this.arrastando = true;
      this.canvas.setPointerCapture?.(e.pointerId);
      const idx = this._indiceNoX(e.clientX);
      this.hoverIdx = idx;
      this._mostrarTooltip(idx, e.clientX);
      this.desenhar();
    });

    this.canvas.addEventListener("pointermove", (e) => {
      if (!this.frases.length) return;
      const idx = this._indiceNoX(e.clientX);
      this.hoverIdx = idx;
      this._mostrarTooltip(idx, e.clientX);
      this.desenhar();
    });

    const finalizar = (e) => {
      if (!this.arrastando) return;
      this.arrastando = false;
      const idx = this._indiceNoX(e.clientX);
      this.tooltip.hidden = true;
      this.aoSelecionar?.(idx);
    };

    this.canvas.addEventListener("pointerup", finalizar);
    this.canvas.addEventListener("pointercancel", () => {
      this.arrastando = false;
      this.tooltip.hidden = true;
    });

    this.canvas.addEventListener("pointerleave", () => {
      if (!this.arrastando) {
        this.hoverIdx = -1;
        this.tooltip.hidden = true;
        this.desenhar();
      }
    });

    this.canvas.addEventListener("keydown", (e) => {
      if (!this.frases.length) return;
      if (e.key === "ArrowRight") {
        e.preventDefault();
        this.aoSelecionar?.(Math.min(this.frases.length - 1, this.atual + 1));
      } else if (e.key === "ArrowLeft") {
        e.preventDefault();
        this.aoSelecionar?.(Math.max(0, this.atual - 1));
      } else if (e.key === "Home") {
        e.preventDefault();
        this.aoSelecionar?.(0);
      } else if (e.key === "End") {
        e.preventDefault();
        this.aoSelecionar?.(this.frases.length - 1);
      }
    });
  }

  desenhar(tempo = 0) {
    const ctx = this.ctx;
    const w = this.largura;
    const h = this.altura;
    ctx.clearRect(0, 0, w, h);

    const n = this.frases.length;
    if (n === 0) return;

    // Se houver mais frases do que colunas visíveis (~2px cada), agrupa por bucket
    const maxBarras = Math.max(1, Math.floor(w / 2.2));
    const agrupar = n > maxBarras;
    const totalColunas = agrupar ? maxBarras : n;
    const passo = w / totalColunas;
    const largBarra = Math.max(1.5, Math.min(22, passo * 0.70));
    const pulso = this.tocando && !this.reduzMovimento
      ? 0.88 + 0.12 * Math.sin(tempo / 180)
      : 1;

    // Encontra min/max do capítulo para destacar bem a diferença entre frases curtas e longas
    let minLen = Infinity;
    let maxLen = 0;
    for (let i = 0; i < n; i++) {
      const l = this.frases[i].texto.length;
      if (l < minLen) minLen = l;
      if (l > maxLen) maxLen = l;
    }
    const spanLen = Math.max(40, maxLen - minLen);

    for (let col = 0; col < totalColunas; col++) {
      let idxIni, idxFim;
      if (agrupar) {
        idxIni = Math.floor((col / totalColunas) * n);
        idxFim = Math.max(idxIni + 1, Math.floor(((col + 1) / totalColunas) * n));
      } else {
        idxIni = col;
        idxFim = col + 1;
      }

      let somaTam = 0;
      let cont = 0;
      for (let i = idxIni; i < idxFim; i++) {
        somaTam += this.frases[i].texto.length;
        cont++;
      }
      const media = somaTam / Math.max(1, cont);
      const frac = Math.max(0, Math.min(1, (media - minLen) / spanLen));
      const norm = 0.12 + 0.88 * Math.pow(frac, 0.82);

      const ehAtual = this.atual >= idxIni && this.atual < idxFim;
      const ehHover = this.hoverIdx >= idxIni && this.hoverIdx < idxFim;
      const tocada = idxFim <= this.atual;

      let altBarra = norm * (h - 6) + 3;
      if (ehAtual) {
        altBarra = Math.min(h, Math.max(altBarra, h * 0.78) * pulso);
      }

      const x = col * passo + (passo - largBarra) / 2;
      const y = (h - altBarra) / 2;

      if (ehAtual || ehHover) {
        ctx.fillStyle = this.corCheia;
        ctx.globalAlpha = 1;
      } else if (tocada) {
        ctx.fillStyle = this.corCheia;
        ctx.globalAlpha = 0.85;
      } else {
        ctx.fillStyle = this.corTrilha;
        ctx.globalAlpha = 1;
      }
      ctx.fillRect(x, y, largBarra, altBarra);
    }
    ctx.globalAlpha = 1;
  }
}

/**
 * Divide uma frase em tokens com pesos proporcionais ao tamanho + pausas de pontuação.
 */
export function calcularPesosPalavras(texto) {
  const partes = texto.split(/(\s+)/);
  const itens = [];
  let total = 0;
  for (const parte of partes) {
    if (!parte) continue;
    if (/^\s+$/.test(parte)) {
      itens.push({ texto: parte, ehPalavra: false, inicio: 0, fim: 0 });
      continue;
    }
    let peso = Math.max(1.5, parte.length * 0.8);
    if (/[.!?;:]$/.test(parte)) peso += 4.5;
    else if (/[,—–-]$/.test(parte)) peso += 2.2;
    itens.push({ texto: parte, ehPalavra: true, inicio: total, fim: total + peso });
    total += peso;
  }
  return { itens, total: Math.max(1, total) };
}

export function renderizarCapituloPagina(container, dadosCap, aoClicarFrase) {
  container.textContent = "";
  const mapaFrases = new Map();
  const listaFrases = [];

  for (const bloco of dadosCap.blocos || []) {
    const elBloco = document.createElement(bloco.tipo === "titulo" ? "h2" : "p");
    elBloco.className = bloco.tipo === "titulo" ? "bloco-titulo" : "bloco-paragrafo";

    for (let idx = 0; idx < bloco.frases.length; idx++) {
      const f = bloco.frases[idx];
      if (idx > 0) {
        elBloco.appendChild(document.createTextNode(" "));
      }
      const span = document.createElement("span");
      span.className = "frase";
      span.dataset.frase = String(f.i);
      span.textContent = f.texto;
      span.addEventListener("click", () => aoClicarFrase(f.i));
      elBloco.appendChild(span);

      mapaFrases.set(f.i, { el: span, texto: f.texto, pesos: null });
      listaFrases.push(f);
    }
    container.appendChild(elBloco);
  }

  return { mapaFrases, listaFrases };
}

export function aplicarDestaquePalavra(el, info, progresso, ativo) {
  if (!el || !info) return;
  if (!ativo) {
    if (el.childNodes.length !== 1 || el.firstChild?.nodeType !== Node.TEXT_NODE) {
      el.textContent = info.texto;
    }
    return;
  }

  if (!info.pesos) {
    info.pesos = calcularPesosPalavras(info.texto);
  }
  const { itens, total } = info.pesos;
  const alvo = Math.max(0, Math.min(total - 0.001, progresso * total));

  let idxPalavra = -1;
  for (let i = 0; i < itens.length; i++) {
    const it = itens[i];
    if (it.ehPalavra && alvo >= it.inicio && alvo < it.fim) {
      idxPalavra = i;
      break;
    }
  }
  if (el.dataset.palavraIdx === String(idxPalavra)) return;
  el.dataset.palavraIdx = String(idxPalavra);

  el.textContent = "";
  for (let i = 0; i < itens.length; i++) {
    const it = itens[i];
    if (i === idxPalavra) {
      const mark = document.createElement("span");
      mark.className = "palavra-atual";
      mark.textContent = it.texto;
      el.appendChild(mark);
    } else {
      el.appendChild(document.createTextNode(it.texto));
    }
  }
}

export function renderizarSumario(container, capitulos, capituloAtual, filtro, aoEscolher) {
  container.textContent = "";
  const termo = (filtro || "").trim().toLowerCase();
  const filtrados = (capitulos || []).filter((c) =>
    !termo || (c.titulo || "").toLowerCase().includes(termo)
  );

  if (filtrados.length === 0) {
    const vazio = document.createElement("p");
    vazio.className = "cartao-etapa";
    vazio.style.padding = "12px 14px";
    vazio.textContent = "Nenhum capítulo encontrado.";
    container.appendChild(vazio);
    return;
  }

  for (const cap of filtrados) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "item-sumario" + (cap.indice === capituloAtual ? " ativo" : "");
    const titulo = document.createElement("span");
    titulo.className = "item-sumario-titulo";
    titulo.textContent = cap.titulo || `Capítulo ${cap.indice + 1}`;
    const num = document.createElement("span");
    num.className = "item-sumario-num";
    num.textContent = String(cap.indice + 1);
    btn.appendChild(titulo);
    btn.appendChild(num);
    btn.addEventListener("click", () => aoEscolher(cap.indice));
    container.appendChild(btn);
  }
}
