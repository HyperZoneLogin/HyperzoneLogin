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

package icu.h2l.login.command

import com.mojang.brigadier.CommandDispatcher
import com.velocitypowered.api.command.CommandSource
import icu.h2l.api.config.HZLConfigRegistry
import icu.h2l.login.HyperZoneLoginMain
import icu.h2l.login.config.CoreConfig
import icu.h2l.login.message.MessageService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.logger.slf4j.ComponentLogger
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import util.MockStaticUtil

class HyperZoneLoginCommandTest {
    @TempDir
    lateinit var tempDir: Path

    private val main = mockk<HyperZoneLoginMain>()
    private lateinit var messageService: MessageService

    private val success = HZLConfigRegistry.BatchResult(listOf("core", "safe", "auth-offline"), emptyMap())
    private val partial = HZLConfigRegistry.BatchResult(
        succeeded = listOf("core"),
        failed = linkedMapOf(
            "safe" to IllegalStateException("boom"),
            "auth-offline" to IllegalStateException(),
        ),
    )

    @BeforeEach
    fun setUp() {
        MockStaticUtil.setCoreConfig(CoreConfig())
        mockkObject(HZLConfigRegistry)
        every { HyperZoneLoginMain.getInstance() } returns main
        val messages = tempDir.resolve("messages")
        Files.createDirectories(messages)
        Files.writeString(
            messages.resolve("zh_cn.conf"),
            """
            hzl {
                reloaded = "reload-ok:<count>"
                reload-partial = "reload-partial:<count>:<failed>"
                config-updated = "update-ok:<count>"
                config-update-partial = "update-partial:<count>:<failed>"
                config-failure = "failure:<id>:<reason>"
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        messageService = MessageService(tempDir, ComponentLogger.logger("HyperZoneLoginCommandTest"))
        messageService.reload()
        every { main.messageService } returns messageService
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(HZLConfigRegistry)
        MockStaticUtil.clear()
    }

    private fun run(command: String): List<String> =
        runComponents(command).map { PlainTextComponentSerializer.plainText().serialize(it) }

    private fun runComponents(command: String): List<Component> {
        val replies = mutableListOf<Component>()
        val source = mockk<CommandSource>()
        every { source.hasPermission(any()) } returns true
        every { source.sendMessage(any<Component>()) } answers {
            replies += firstArg<Component>()
        }
        val dispatcher = CommandDispatcher<CommandSource>()
        dispatcher.root.addChild(HyperZoneLoginCommand(mockk()).createCommand().node)
        dispatcher.execute(command, source)
        return replies
    }

    @Test
    fun `reload reports success or the configs that failed`() {
        every { main.reloadRuntimeConfigs() } returns success
        assertEquals(listOf("reload-ok:3"), run("hzl reload"))

        every { main.reloadRuntimeConfigs() } returns partial
        assertEquals(
            listOf(
                "reload-partial:1:2",
                "failure:auth-offline:IllegalStateException",
                "failure:safe:boom",
            ),
            run("hzl reload"),
        )
    }

    @Test
    fun `update reports the count and the configs that failed`() {
        every { HZLConfigRegistry.updateAll() } returns success
        assertEquals(
            listOf("update-ok:3"),
            run("hzl config update"),
        )

        every { HZLConfigRegistry.updateAll() } returns partial
        assertEquals(
            listOf(
                "update-partial:1:2",
                "failure:auth-offline:IllegalStateException",
                "failure:safe:boom",
            ),
            run("hzl config update"),
        )
    }
}
