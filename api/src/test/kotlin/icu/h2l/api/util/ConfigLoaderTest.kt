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

package icu.h2l.api.util

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.spongepowered.configurate.objectmapping.ConfigSerializable
import org.spongepowered.configurate.objectmapping.meta.Comment
import java.nio.file.Files
import java.nio.file.Path

class ConfigLoaderTest {

    @ConfigSerializable
    data class ProbeConfig(
        @Comment("probe.a")
        val a: String = "a-default",
        @Comment("probe.n")
        val n: Int = 1,
    )

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `saveConfig keeps user comments and unknown keys`() {
        val path = tempDir.resolve("probe.conf")
        Files.writeString(path, "# 用户注释\na=old\nunknown=keep-me\n")

        ConfigLoader.saveConfig(path, ProbeConfig(a = "new"))

        val text = Files.readString(path)
        assertTrue(text.contains("a=new"), text)
        assertTrue(text.contains("用户注释") && text.contains("keep-me"), text)
    }
}
