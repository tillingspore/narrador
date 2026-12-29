/**
 * Renderização da Biblioteca, destaque do livro mais recente e importação.
 */

export const CORES_LIVRO = [
  { fundo: "#2B3FF2", texto: "#FFFFFF", btnTexto: "#2B3FF2", tintaEscura: false }, // 0 azul
  { fundo: "#FF5A4F", texto: "#14122B", btnTexto: "#FFFFFF", tintaEscura: true },  // 1 coral
  { fundo: "#00805F", texto: "#FFFFFF", btnTexto: "#00805F", tintaEscura: false }, // 2 verde
  { fundo: "#FFC21A", texto: "#14122B", btnTexto: "#FFFFFF", tintaEscura: true },  // 3 amarelo
  { fundo: "#D6247F", texto: "#FFFFFF", btnTexto: "#D6247F", tintaEscura: false }, // 4 magenta
  { fundo: "#087682", texto: "#FFFFFF", btnTexto: "#087682", tintaEscura: false }, // 5 turquesa
  { fundo: "#7A3FF2", texto: "#FFFFFF", btnTexto: "#7A3FF2", tintaEscura: false }, // 6 violeta
  { fundo: "#FF7A1A", texto: "#14122B", btnTexto: "#FFFFFF", tintaEscura: true },  // 7 laranja
];

export function paletaLivro(corIndice) {
  const idx = Math.abs(Number(corIndice) || 0) % CORES_LIVRO.length;
  return CORES_LIVRO[idx];
}

function iconePlay(tamanho = 16) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("width", String(tamanho));
  svg.setAttribute("height", String(tamanho));
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("fill", "currentColor");
  svg.setAttribute("aria-hidden", "true");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", "M7 5l13 7-13 7V5z");
  svg.appendChild(path);
  return svg;
}

function iconeLixeira(tamanho = 18) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("width", String(tamanho));
  svg.setAttribute("height", String(tamanho));
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("fill", "none");
  svg.setAttribute("stroke", "currentColor");
  svg.setAttribute("stroke-width", "2");
  svg.setAttribute("stroke-linecap", "round");
  svg.setAttribute("stroke-linejoin", "round");
  svg.setAttribute("aria-hidden", "true");
  const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
  path.setAttribute("d", "M3 6h18M8 6V4h8v2M19 6l-1 14H6L5 6");
  svg.appendChild(path);
  return svg;
}

function calcularPercentual(livro) {
  if (typeof livro.progresso_pct === "number") {
    return Math.max(0, Math.min(100, Math.round(livro.progresso_pct)));
  }
  const totalCaps = livro.total_capitulos || livro.capitulos?.length || 0;
  if (totalCaps > 0) {
    return Math.min(100, Math.round((livro.capitulo / totalCaps) * 100));
  }
  if ((livro.capitulo || 0) === 0 && (livro.frase || 0) === 0) return 0;
  return 1;
}

function criarBarraProgresso(pct, tintaEscura) {
  const wrap = document.createElement("div");
  wrap.className = "barra-progresso-wrapper" + (tintaEscura ? " tinta-escura" : "");
  const cheia = document.createElement("div");
  cheia.className = "barra-progresso-cheia";
  cheia.style.width = `${pct}%`;
  wrap.appendChild(cheia);
  return wrap;
}

function selecionarGeracaoSelo(livro, vozAtual) {
  const lista = Array.isArray(livro.geracoes) ? livro.geracoes : [];
  if (!lista.length) return null;
  if (vozAtual) {
    const daVoz = lista.find((g) => g.voz === vozAtual);
    if (daVoz) return daVoz;
  }
  const gerandoQualquer = lista.find((g) => g.estado === "gerando");
  if (gerandoQualquer) return gerandoQualquer;
  const pronto = lista.find((g) => g.pronto);
  if (pronto) return pronto;
  return lista[0];
}

function geracaoDaVoz(livro, vozAtual) {
  const lista = Array.isArray(livro.geracoes) ? livro.geracoes : [];
  if (!vozAtual) return null;
  return lista.find((g) => g.voz === vozAtual) || null;
}

function motivoIndisponivel(geracao) {
  if (geracao?.pronto) return "";
  if (geracao?.estado === "gerando") {
    return `Preparando ${geracao.porcentagem ?? geracao.pct ?? 0}%`;
  }
  if (geracao?.estado === "pausado") {
    return `Preparo pausado (${geracao.porcentagem ?? geracao.pct ?? 0}%)`;
  }
  if (geracao?.estado === "erro") {
    return geracao.mensagem || "Preparo falhou";
  }
  return "Prepare o livro nesta voz para ouvir";
}

function criarSeloPreparo(geracao, tintaEscura) {
  if (!geracao) return null;
  const pct = geracao.porcentagem ?? geracao.pct ?? 0;
  let texto = "";
  if (geracao.estado === "gerando") {
    texto = `Preparando ${pct}%`;
  } else if (geracao.pronto || geracao.estado === "pronto") {
    texto = geracao.modo === "janela" ? "Pronto para ouvir · janela" : "Pronto para ouvir";
  } else if (geracao.estado === "pausado") {
    texto = `Pausado · ${pct}%`;
  } else if (geracao.estado === "erro") {
    texto = "Preparo falhou";
  } else {
    return null;
  }
  const selo = document.createElement("span");
  selo.className = "selo-preparo" + (tintaEscura ? " tinta-escura" : "");
  selo.dataset.estadoPreparo = geracao.estado;
  selo.textContent = texto;
  return selo;
}

function criarHeroLivro(livro, acoes, vozAtual) {
  const pal = paletaLivro(livro.cor);
  const hero = document.createElement("article");
  hero.className = "hero-livro";
  hero.style.setProperty("--cor-cartao", pal.fundo);
  hero.style.setProperty("--cor-texto-cartao", pal.texto);
  hero.style.setProperty("--cor-cartao-btn-texto", pal.btnTexto);

  const info = document.createElement("div");
  info.className = "hero-info";

  const cab = document.createElement("div");
  cab.className = "hero-cabecalho";

  const metaLinha = document.createElement("div");
  metaLinha.className = "hero-meta-linha";
  const meta = document.createElement("div");
  meta.className = "hero-meta";
  const pct = calcularPercentual(livro);
  const textoMeta = livro.aberto_em ? "Aberto recentemente" : "Adicionado recentemente";
  meta.textContent = textoMeta;
  metaLinha.appendChild(meta);

  const seloHero = criarSeloPreparo(selecionarGeracaoSelo(livro, vozAtual), pal.tintaEscura);
  if (seloHero) metaLinha.appendChild(seloHero);
  cab.appendChild(metaLinha);

  const titulo = document.createElement("h1");
  titulo.className = "hero-titulo";
  titulo.textContent = livro.titulo || "Sem título";
  cab.appendChild(titulo);

  if (livro.autor) {
    const autor = document.createElement("p");
    autor.className = "hero-autor";
    autor.textContent = livro.autor;
    cab.appendChild(autor);
  }
  info.appendChild(cab);

  const rodape = document.createElement("div");
  rodape.className = "hero-rodape";

  const gerVoz = geracaoDaVoz(livro, vozAtual);
  const prontoVoz = Boolean(gerVoz?.pronto);
  const btnOuvir = document.createElement("button");
  btnOuvir.type = "button";
  btnOuvir.className = "btn-hero-ouvir";
  btnOuvir.disabled = !prontoVoz;
  if (!prontoVoz) {
    btnOuvir.title = motivoIndisponivel(gerVoz);
  }
  btnOuvir.appendChild(iconePlay(18));
  const spanOuvir = document.createElement("span");
  spanOuvir.textContent = (livro.capitulo > 0 || livro.frase > 0) ? "Continuar ouvindo" : "Ouvir";
  btnOuvir.appendChild(spanOuvir);
  btnOuvir.addEventListener("click", (e) => {
    e.stopPropagation();
    if (!prontoVoz) return;
    acoes.abrir(livro.id, true);
  });
  rodape.appendChild(btnOuvir);

  const btnAbrir = document.createElement("button");
  btnAbrir.type = "button";
  btnAbrir.className = "btn-hero-secundario";
  btnAbrir.textContent = "Abrir leitura";
  btnAbrir.addEventListener("click", (e) => {
    e.stopPropagation();
    acoes.abrir(livro.id, false);
  });
  rodape.appendChild(btnAbrir);

  const progBloco = document.createElement("div");
  progBloco.className = "hero-progresso-bloco";
  progBloco.appendChild(criarBarraProgresso(pct, pal.tintaEscura));
  const pctEl = document.createElement("span");
  pctEl.className = "hero-pct";
  pctEl.textContent = `${pct}%`;
  progBloco.appendChild(pctEl);
  rodape.appendChild(progBloco);

  info.appendChild(rodape);
  hero.appendChild(info);

  if (livro.tem_capa) {
    const img = document.createElement("img");
    img.className = "hero-capa";
    img.src = `/api/livros/${encodeURIComponent(livro.id)}/capa`;
    img.alt = `Capa de ${livro.titulo || "livro"}`;
    img.loading = "lazy";
    hero.appendChild(img);
  }

  const btnExcluir = document.createElement("button");
  btnExcluir.type = "button";
  btnExcluir.className = "btn-icone hero-excluir";
  btnExcluir.style.color = pal.texto;
  btnExcluir.setAttribute("aria-label", `Excluir ${livro.titulo}`);
  btnExcluir.title = "Excluir livro";
  btnExcluir.appendChild(iconeLixeira(18));
  btnExcluir.addEventListener("click", (e) => {
    e.stopPropagation();
    acoes.excluir(livro);
  });
  hero.appendChild(btnExcluir);

  hero.addEventListener("click", () => acoes.abrir(livro.id, false));
  return hero;
}

function criarCartaoLivro(livro, acoes, vozAtual) {
  const pal = paletaLivro(livro.cor);
  const card = document.createElement("article");
  card.className = "cartao-livro";
  card.style.setProperty("--cor-cartao", pal.fundo);
  card.style.setProperty("--cor-texto-cartao", pal.texto);
  card.style.setProperty("--cor-cartao-btn-texto", pal.btnTexto);

  if (livro.status === "processando") {
    card.classList.add("estado-processando");
    const topo = document.createElement("div");
    topo.className = "cartao-topo";
    const titulo = document.createElement("h3");
    titulo.className = "cartao-titulo";
    titulo.textContent = livro.titulo || "Importando livro…";
    topo.appendChild(titulo);
    const etapa = document.createElement("p");
    etapa.className = "cartao-etapa";
    etapa.textContent = livro.etapa || "Processando…";
    topo.appendChild(etapa);
    card.appendChild(topo);

    const rodape = document.createElement("div");
    rodape.className = "cartao-rodape";
    const pct = Math.max(0, Math.min(100, Math.round((livro.fracao || 0) * 100)));
    const barra = document.createElement("div");
    barra.className = "barra-importacao";
    const cheia = document.createElement("div");
    cheia.className = "barra-importacao-cheia";
    cheia.style.width = `${Math.max(4, pct)}%`;
    barra.appendChild(cheia);
    rodape.appendChild(barra);
    const pctTxt = document.createElement("span");
    pctTxt.className = "cartao-etapa";
    pctTxt.textContent = `${pct}%`;
    rodape.appendChild(pctTxt);
    card.appendChild(rodape);
    return card;
  }

  if (livro.status === "erro") {
    card.classList.add("estado-erro");
    const topo = document.createElement("div");
    topo.className = "cartao-topo";
    const titulo = document.createElement("h3");
    titulo.className = "cartao-titulo";
    titulo.textContent = livro.titulo || "Falha na importação";
    topo.appendChild(titulo);
    const msg = document.createElement("p");
    msg.className = "cartao-erro-msg";
    msg.textContent = livro.erro || "Não foi possível importar este arquivo.";
    topo.appendChild(msg);
    card.appendChild(topo);

    const rodape = document.createElement("div");
    rodape.className = "cartao-rodape";
    const btnRem = document.createElement("button");
    btnRem.type = "button";
    btnRem.className = "btn btn-perigo";
    btnRem.textContent = "Remover";
    btnRem.addEventListener("click", (e) => {
      e.stopPropagation();
      acoes.excluir(livro);
    });
    rodape.appendChild(btnRem);
    card.appendChild(rodape);
    return card;
  }

  // Livro pronto
  const pct = calcularPercentual(livro);
  const corpo = document.createElement("div");

  if (livro.tem_capa) {
    card.classList.add("com-capa");
    const img = document.createElement("img");
    img.className = "cartao-capa-img";
    img.src = `/api/livros/${encodeURIComponent(livro.id)}/capa`;
    img.alt = `Capa de ${livro.titulo || "livro"}`;
    img.loading = "lazy";
    card.appendChild(img);
    corpo.className = "cartao-capa-corpo";
  } else {
    corpo.className = "cartao-capa-corpo";
    corpo.style.padding = "0";
  }

  const topo = document.createElement("div");
  topo.className = "cartao-topo";
  const seloCard = criarSeloPreparo(selecionarGeracaoSelo(livro, vozAtual), pal.tintaEscura);
  if (seloCard) topo.appendChild(seloCard);
  const titulo = document.createElement("h3");
  titulo.className = "cartao-titulo";
  titulo.textContent = livro.titulo || "Sem título";
  topo.appendChild(titulo);
  if (livro.autor) {
    const autor = document.createElement("p");
    autor.className = "cartao-autor";
    autor.textContent = livro.autor;
    topo.appendChild(autor);
  }
  corpo.appendChild(topo);

  const rodape = document.createElement("div");
  rodape.className = "cartao-rodape";

  const progLinha = document.createElement("div");
  progLinha.className = "cartao-progresso-linha";
  progLinha.appendChild(criarBarraProgresso(pct, pal.tintaEscura));
  const pctEl = document.createElement("span");
  pctEl.className = "hero-pct";
  pctEl.textContent = `${pct}%`;
  progLinha.appendChild(pctEl);
  rodape.appendChild(progLinha);

  const acoesRow = document.createElement("div");
  acoesRow.className = "cartao-acoes";
  const gerVoz = geracaoDaVoz(livro, vozAtual);
  const prontoVoz = Boolean(gerVoz?.pronto);
  const btnOuvir = document.createElement("button");
  btnOuvir.type = "button";
  btnOuvir.className = "btn-cartao-ouvir";
  btnOuvir.disabled = !prontoVoz;
  if (!prontoVoz) {
    btnOuvir.title = motivoIndisponivel(gerVoz);
  }
  btnOuvir.appendChild(iconePlay(15));
  const spanOuvir = document.createElement("span");
  spanOuvir.textContent = "Ouvir";
  btnOuvir.appendChild(spanOuvir);
  btnOuvir.addEventListener("click", (e) => {
    e.stopPropagation();
    if (!prontoVoz) return;
    acoes.abrir(livro.id, true);
  });
  acoesRow.appendChild(btnOuvir);
  rodape.appendChild(acoesRow);

  corpo.appendChild(rodape);
  card.appendChild(corpo);

  const btnExcluir = document.createElement("button");
  btnExcluir.type = "button";
  btnExcluir.className = "btn-icone cartao-excluir";
  btnExcluir.setAttribute("aria-label", `Excluir ${livro.titulo}`);
  btnExcluir.title = "Excluir livro";
  btnExcluir.appendChild(iconeLixeira(16));
  btnExcluir.addEventListener("click", (e) => {
    e.stopPropagation();
    acoes.excluir(livro);
  });
  card.appendChild(btnExcluir);

  card.addEventListener("click", () => acoes.abrir(livro.id, false));
  return card;
}

export function renderizarBiblioteca({ livros, formatos, vozAtual, elementos, acoes }) {
  const { destaque, estante, vazia, formatosEl } = elementos;
  destaque.textContent = "";
  estante.textContent = "";

  if (!livros || livros.length === 0) {
    destaque.hidden = true;
    estante.hidden = true;
    vazia.hidden = false;
    if (formatos?.extensoes?.length) {
      formatosEl.textContent = `Formatos aceitos: ${formatos.extensoes.join(", ")}`;
    } else {
      formatosEl.textContent = "";
    }
    return;
  }

  vazia.hidden = true;
  estante.hidden = false;

  const primeiroPronto = livros.find((l) => l.status === "pronto");
  let livrosEstante = livros;

  if (primeiroPronto) {
    destaque.hidden = false;
    destaque.appendChild(criarHeroLivro(primeiroPronto, acoes, vozAtual));
    livrosEstante = livros.filter((l) => l.id !== primeiroPronto.id);
  } else {
    destaque.hidden = true;
  }

  if (livrosEstante.length > 0) {
    const cab = document.createElement("div");
    cab.className = "estante-cabecalho";
    const h2 = document.createElement("h2");
    h2.className = "estante-titulo";
    h2.textContent = primeiroPronto ? "Na estante" : "Seus livros";
    cab.appendChild(h2);
    const cont = document.createElement("span");
    cont.className = "estante-contagem";
    cont.textContent = livrosEstante.length === 1 ? "1 livro" : `${livrosEstante.length} livros`;
    cab.appendChild(cont);
    estante.appendChild(cab);

    const grade = document.createElement("div");
    grade.className = "estante-grade";
    for (const livro of livrosEstante) {
      grade.appendChild(criarCartaoLivro(livro, acoes, vozAtual));
    }
    estante.appendChild(grade);
  }
}
