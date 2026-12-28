package top.rootu.dddplayer.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CardboardParamsParserTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `distortion coefficients`() {
        // Поле 8, упакованные 0.5 и 0.25; перед ним строка производителя (поле 1), ее пропускаем
        val profile = CardboardParamsParser.parseProtobuf(bytes(0x0A, 2, 65, 66, 0x42, 8, 0, 0, 0, 0x3F, 0, 0, 0x80, 0x3E))
        assertEquals(0.5f, profile.k1, 0f)
        assertEquals(0.25f, profile.k2, 0f)
    }

    @Test(timeout = 5000)
    fun `a negative length does not send the parser in circles`() {
        // Длина -6 вернула бы к началу этого же поля
        assertThrows(IllegalArgumentException::class.java) {
            CardboardParamsParser.parseProtobuf(bytes(0x0A, 0xFA, 0xFF, 0xFF, 0xFF, 0x0F))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CardboardParamsParser.parseProtobuf(bytes(0x42, 0xFA, 0xFF, 0xFF, 0xFF, 0x0F))
        }
    }
}
