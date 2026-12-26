/*
 * This file is part of HyperZoneLogin, licensed under the GNU Affero General Public License v3.0 or later.
 *
 * Copyright (C) ksqeib (庆灵) <ksqeib@qq.com>
 * Copyright (C) contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package icu.h2l.login.message

import icu.h2l.login.config.CoreConfig
import icu.h2l.login.config.MessagesConfig
import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.spongepowered.configurate.hocon.HoconConfigurationLoader
import util.MockStaticUtil
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class MessageServiceTest {
    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() = MockStaticUtil.setCoreConfig(CoreConfig())

    @AfterEach
    fun tearDown() = MockStaticUtil.clear()

    @Test
    fun `normalizes short and hyphenated locale keys`() {
        val service = newService()

        assertEquals("en_us", service.normalizeLocaleKey("en"))
        assertEquals("zh_cn", service.normalizeLocaleKey("zh-CN"))
    }

    @Test
    fun `copies bundled locale files on load`() {
        val service = newService()

        service.reload()

        assertTrue(Files.exists(tempDir.resolve("messages/en_us.conf")))
        assertTrue(Files.exists(tempDir.resolve("messages/zh_cn.conf")))
    }

    @Test
    fun `follows the current default locale without reloading`() {
        writeMessage("zh_cn", "hzl { reloaded = \"zh-template\" }")
        writeMessage("en_us", "hzl { reloaded = \"en-template\" }")
        val service = newService()
        service.reload()
        assertEquals("zh-template", service.resolveTemplate(null, MessageKeys.HzlCommand.RELOADED))

        setDefaultLocale("en_us")

        assertEquals("en-template", service.resolveTemplate(null, MessageKeys.HzlCommand.RELOADED))
    }

    @Test
    fun `falls back to english when a locale without bundled templates misses a key`() {
        setDefaultLocale("fr_fr")
        writeMessage("fr_fr", "common {}")
        writeMessage("en_us", "common { only-player = \"en-fallback\" }")
        val service = newService()
        service.reload()

        assertEquals(
            "en-fallback",
            service.resolveTemplate("fr_fr", MessageKeys.Common.ONLY_PLAYER)
        )
    }

    @Test
    fun `missing keys fall back to the bundled templates of the same locale first`() {
        writeMessage("zh_cn", "hzl { reloaded = \"自定义\" }")
        writeMessage("en_us", "common { only-player = \"Custom\" }")
        val service = newService()
        service.reload()

        assertEquals("自定义", service.resolveTemplate("zh_cn", MessageKeys.HzlCommand.RELOADED))
        assertEquals(
            bundledTemplate("zh_cn", MessageKeys.Common.ONLY_PLAYER),
            service.resolveTemplate("zh_cn", MessageKeys.Common.ONLY_PLAYER)
        )
        assertEquals("Custom", service.resolveTemplate("en_us", MessageKeys.Common.ONLY_PLAYER))
        assertEquals(
            bundledTemplate("en_us", MessageKeys.HzlCommand.RELOADED),
            service.resolveTemplate("en_us", MessageKeys.HzlCommand.RELOADED)
        )
    }

    @Test
    fun `bundled locales define every message key`() {
        val keys = messageKeys(MessageKeys::class.java)
        for (locale in listOf("en_us", "zh_cn")) {
            val resource = javaClass.classLoader.getResource("messages/$locale.conf")
            val node = HoconConfigurationLoader.builder().url(resource).build().load()
            val missing = keys.filter { node.node(*it.split('.').toTypedArray()).string.isNullOrBlank() }
            assertEquals(emptyList<String>(), missing, "内置 $locale 缺少文案")
        }
    }

    private fun messageKeys(type: Class<*>): List<String> =
        type.declaredFields.mapNotNull { it.get(null) as? String } + type.declaredClasses.flatMap(::messageKeys)

    private fun writeMessage(locale: String, content: String) {
        val directory = tempDir.resolve("messages")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("$locale.conf"), content, StandardCharsets.UTF_8)
    }

    private fun bundledTemplate(locale: String, key: String): String {
        val resource = javaClass.classLoader.getResource("messages/$locale.conf")!!
        val node = HoconConfigurationLoader.builder().url(resource).build().load()
        return node.node(*key.split('.').toTypedArray()).string!!
    }

    private fun setDefaultLocale(locale: String) {
        val messages = HoconConfigurationLoader.builder()
            .buildAndLoadString("default-locale = $locale")
            .get(MessagesConfig::class.java)!!
        MockStaticUtil.setCoreConfig(CoreConfig(messages = messages))
    }

    private fun newService(): MessageService {
        return MessageService(tempDir, ComponentLogger.logger("MessageServiceTest"))
    }
}

