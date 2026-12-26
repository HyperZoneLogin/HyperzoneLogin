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

package icu.h2l.login.config.i18n

import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class ConfigCommentI18nServiceTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `translates with the current default locale`() {
        val directory = tempDir.resolve("config-comments")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("zh_cn.conf"), "\"config.test.sample\" = \"中文注释\"", StandardCharsets.UTF_8)
        Files.writeString(directory.resolve("en_us.conf"), "\"config.test.sample\" = \"English comment\"", StandardCharsets.UTF_8)

        var locale = "zh_cn"
        val service = ConfigCommentI18nService(tempDir, ComponentLogger.logger("ConfigCommentI18nServiceTest")) { locale }
        assertEquals("中文注释", service.translate("config.test.sample"))

        locale = "en_us"
        assertEquals("English comment", service.translate("config.test.sample"))
    }
}
