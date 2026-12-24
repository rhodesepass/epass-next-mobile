package cc.iccmc.epassnext.wireless

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.random.Random

class DeviceFeaturesTest {
    @Test fun fileProgressUsesTransferredBytes() {
        assertNull(fileTransferFraction(0, 0))
        assertEquals(0.165512f, fileTransferFraction(951360, 5747981)!!, 0.000001f)
        assertEquals(1f, fileTransferFraction(5747981, 5747981))
    }

    @Test fun smallFilesStayOnBluetooth() {
        assertFalse(needsFileWifi(0))
        assertFalse(needsFileWifi(65536))
        assertTrue(needsFileWifi(65537))
        assertThrows(IllegalArgumentException::class.java) { needsFileWifi(-1) }
    }

    @Test fun menuAndClockRefreshIndependently() = runBlocking {
        for (failMenu in listOf(false, true)) {
            for (failClock in listOf(false, true)) {
                val calls = mutableListOf<String>()
                val warning = refreshSettings(
                    { calls += "settings"; if (failMenu) error("menu") },
                    { calls += "clock"; if (failClock) error("clock") },
                )
                assertEquals(listOf("settings", "clock"), calls)
                assertEquals(failMenu, "菜单" in warning)
                assertEquals(failClock, "时间" in warning)
            }
        }
    }

    @Test fun settingsReadAndWriteRequireValidValuesAndReceipt() {
        val values = byteArrayOf(5, 0, 1, 0, 2, 4, 1, 0)
        var calls = 0
        val service = WirelessFiles { req ->
            calls++
            val header = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(19, header.getShort(6).toInt())
            assertEquals(1, header.getInt(28))
            assertEquals(47, req[32].toInt())
            if (calls == 1) assertEquals(0, header.getInt(24))
            else assertArrayEquals(byteArrayOf(0, 7), req.copyOfRange(33, req.size))
            req.copyOf(32).also {
                ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 8).putInt(28, 0)
            } + values
        }
        assertEquals(4, service.menuSettings()[MenuField.Interval])
        assertThrows(IllegalArgumentException::class.java) { service.menuSettings(MenuField.Brightness, 0) }
        assertThrows(IllegalStateException::class.java) { service.menuSettings(MenuField.Brightness, 7) }
        values[0] = 7
        assertEquals(7, service.menuSettings(MenuField.Brightness, 7)[MenuField.Brightness])
        assertEquals(3, calls)
    }

    @Test fun readsDevicePresetAndDeflatedPixelCard() {
        val plain = Base64.getDecoder().decode("AgABAgMEBQYHCAAGBuWNmuWjq+WQjOihjAIAD9I=")
        val preset = PassCard.decode(plain)
        assertEquals("博士", preset.name)
        assertEquals("同行", preset.bio)
        assertArrayEquals(byteArrayOf(2, 0), preset.icon)
        val compressed = Base64.getDecoder().decode("AgIBAgMEBQYHCGNk43y6of9p65QXe5c9Xz3zxfJGRgYmBmYGFobQEQ4AV7U=")
        val custom = PassCard.decode(compressed)
        assertEquals("车站见", custom.bio)
        assertEquals(264, custom.icon.size)
        assertArrayEquals(ByteArray(256) { 0x55 }, custom.icon.copyOfRange(8, 264))
        assertArrayEquals(custom.icon, PassCard.decode(custom.encode()).icon)
        compressed[10]++
        assertThrows(IllegalArgumentException::class.java) { PassCard.decode(compressed) }
        assertThrows(IllegalArgumentException::class.java) { custom.copy(bio = "字".repeat(52)).encode() }
    }

    @Test fun stagedCardIsReadBackAcrossMultipleControlMessages() = runBlocking {
        val card = PassCard(newPassId(), "名".repeat(16), "签".repeat(51), Random(7).nextBytes(264))
        val bytes = mutableListOf<Byte>()
        val status = """{"mode":"awake","configured":true,"enabled":true,"confirmed":true,"peer_id":"${card.id}","rf":"L1","unread":1}"""
        val service = StreetPass { command ->
            assertTrue(command.length <= 224)
            val parts = command.split(' ')
            val offset = parts[1].toInt()
            when (parts.first()) {
                "ble-pass-put" -> {
                    assertEquals(bytes.size, offset)
                    bytes.addAll(Base64.getDecoder().decode(parts[2].removePrefix("b64:")).toList())
                    """{"staged":${bytes.size}}"""
                }
                "ble-pass-commit" -> {
                    assertEquals(bytes.size, offset)
                    assertEquals(2, parts.size)
                    status
                }
                "ble-pass-read" -> "${bytes.size} " + Base64.getEncoder().encodeToString(bytes.drop(offset).take(108).toByteArray())
                else -> error(command)
            }
        }
        assertEquals("awake", service.writeCard(card).mode)
        assertTrue(bytes.size in 217..480)
        assertArrayEquals(card.icon, PassCard.decode(bytes.toByteArray()).icon)
    }

    @Test fun encountersKeepOnlyTheNewestValidEntryForEachId() {
        val row = """{"peer_id":"0102030405060708","ts":10,"name":"博士","icon_kind":0,"preset_id":3,"count":1}"""
        val data = listOf(row, "broken", row.replace("博士", "新昵称").replace(":10,", ":12,")).joinToString("\n")
        val result = parseEncounters(data.encodeToByteArray())
        assertEquals("新昵称", result.entries.single().card.name)
        assertEquals(1, result.failedLines)
        assertFalse(result.incompleteTail)
        assertFalse(result.limited)
    }

    @Test fun malformedUpdatesCannotHideReadableCards() {
        val good = """{"peer_id":"010203040506070A","name":"博士","ts":1}"""
        val newer = good.replace(":1}", ":2}")
        val broken = listOf(
            newer.replace("010203040506070A", "0000000000000000"),
            newer.replace("\"博士\"", "null"),
            newer.replace("\"博士\"", "33"),
            newer.replace("博士", ""),
            newer.replace("博士", "名".repeat(17)),
            newer.dropLast(1) + ""","icon_kind":2}""",
            newer.dropLast(1) + ""","icon_kind":"bad"}""",
            newer.dropLast(1) + ""","bio":null}""",
            newer.dropLast(1) + ""","bio":"${"签".repeat(81)}"}""",
        )
        val damaged = broken.joinToString("\n")
        assertEquals(EncounterInbox(failedLines = broken.size), parseEncounters(damaged.encodeToByteArray()))
        val mixed = parseEncounters("$good\n$damaged\n${good.lowercase()}".encodeToByteArray())
        assertEquals(broken.size, mixed.failedLines)
        assertEquals("010203040506070a", mixed.entries.single().card.id)
        assertEquals("博士", mixed.entries.single().card.name)
        assertEquals(1L, mixed.entries.single().time)
    }

    @Test fun encountersDistinguishEmptyBadAndPartiallyWrittenInboxes() {
        val good = """{"peer_id":"0102030405060708","name":"博士"}"""
        val bad = """{"peer_id":"bad","name":"无效"}"""
        val tail = good.dropLast(2)
        assertEquals(EncounterInbox(), parseEncounters(byteArrayOf()))
        assertEquals(EncounterInbox(), parseEncounters(" \r\n\t".encodeToByteArray()))
        assertEquals(EncounterInbox(failedLines = 2, incompleteTail = true),
            parseEncounters("$bad\n$tail".encodeToByteArray()))
        val mixed = parseEncounters("$bad\r\n$good\n$tail".encodeToByteArray())
        assertEquals("博士", mixed.entries.single().card.name)
        assertEquals(2, mixed.failedLines)
        assertTrue(mixed.incompleteTail)
        val recovered = parseEncounters("$good trailing\n$good".encodeToByteArray())
        assertEquals(1, recovered.entries.size)
        assertEquals(1, recovered.failedLines)
        assertFalse(recovered.incompleteTail)
    }

    @Test fun encountersCountInvalidUtf8AndLimitOnlyDistinctValidCards() {
        val rows = (1..65).map {
            """{"peer_id":"${it.toString(16).padStart(16, '0')}","name":"$it","ts":$it}"""
        }
        val broken = rows.first().encodeToByteArray().also { it[it.lastIndex - 3] = 0xff.toByte() }
        val all = parseEncounters(broken + ("\n" + rows.joinToString("\n")).encodeToByteArray())
        assertEquals(1, all.failedLines)
        assertTrue(all.limited)
        assertEquals((65 downTo 2).map { it.toString() }, all.entries.map { it.card.name })
        val duplicate = parseEncounters((rows.drop(1) + rows.last()).joinToString("\n").encodeToByteArray())
        assertFalse(duplicate.limited)
        assertEquals(0, duplicate.failedLines)
    }
}
