package br.narrador.pc

import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private const val FALSO = """
echo '{"pronto":true}'
while IFS= read -r linha; do
  case "${'$'}linha" in
    *quebra*) echo '{"ok":false,"erro":"falhou de proposito"}' ;;
    *trava*) sleep 30 ;;
    *) destino=${'$'}(printf '%s' "${'$'}linha" | sed 's/.*"destino":"\([^"]*\)".*/\1/'); printf 'audio' > "${'$'}destino"; echo '{"ok":true,"ms":1200}' ;;
  esac
done
"""

class SintetizadorPcTest {
    @Test
    fun `gera, relata falha, mata auxiliar travado e volta a funcionar`() {
        val pasta = Files.createTempDirectory("pc-")
        try {
            SintetizadorPc({ listOf("bash", "-c", FALSO) }, limiteSeg = 2).use { s ->
                val destino = pasta.resolve("a.ogg")
                assertEquals(1200L, s.gerar("chatterbox:contadora", "Olá", destino).duracaoMs)
                assertFailsWith<IOException> { s.gerar("chatterbox:contadora", "quebra", pasta.resolve("b.ogg")) }
                assertFailsWith<IOException> { s.gerar("chatterbox:contadora", "trava", pasta.resolve("c.ogg")) }
                assertEquals(1200L, s.gerar("chatterbox:contadora", "de novo", pasta.resolve("d.ogg")).duracaoMs)
                assertFalse(Files.exists(pasta.resolve("c.ogg")))
                assertFailsWith<IOException> { s.gerar("voz:inexistente", "Olá", destino) }
            }
        } finally {
            pasta.toFile().deleteRecursively()
        }
    }
}
