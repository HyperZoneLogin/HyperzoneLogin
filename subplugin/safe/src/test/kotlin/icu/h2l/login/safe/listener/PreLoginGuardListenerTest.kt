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

package icu.h2l.login.safe.listener

import icu.h2l.api.event.connection.OpenPreLoginEvent
import icu.h2l.login.safe.config.SafeConfig
import icu.h2l.login.safe.service.ConnectionRateLimiter
import icu.h2l.login.safe.service.IpConcurrentOnlineGuard
import icu.h2l.login.safe.service.IpCooldownManager
import icu.h2l.login.safe.service.StrictModeController
import icu.h2l.login.safe.service.UsernameValidator
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.logging.Logger

class PreLoginGuardListenerTest {

    @Test
    fun `channel close releases reserved IP slot without DisconnectEvent`() {
        val guard = IpConcurrentOnlineGuard(enabled = true, maxConcurrent = 1)
        val listener = createListener(guard)
        val firstChannel = EmbeddedChannel()
        val firstEvent = OpenPreLoginEvent(
            uuid = UUID.randomUUID(),
            userName = "Alice",
            host = "localhost",
            playerIp = "1.2.3.4",
            channel = firstChannel,
        )

        listener.onOpenPreLogin(firstEvent)
        assertTrue(firstEvent.allow)
        assertEquals(1, guard.currentCount("1.2.3.4"))

        // 模拟登录阶段直接断连（未触发 Velocity DisconnectEvent）
        firstChannel.close().syncUninterruptibly()
        assertEquals(0, guard.currentCount("1.2.3.4"))

        val secondChannel = EmbeddedChannel()
        val secondEvent = OpenPreLoginEvent(
            uuid = UUID.randomUUID(),
            userName = "Bob",
            host = "localhost",
            playerIp = "1.2.3.4",
            channel = secondChannel,
        )
        listener.onOpenPreLogin(secondEvent)
        assertTrue(secondEvent.allow)
        assertEquals(1, guard.currentCount("1.2.3.4"))

        secondChannel.close().syncUninterruptibly()
        assertEquals(0, guard.currentCount("1.2.3.4"))
    }

    @Test
    fun `already closed channel releases reserved IP slot immediately`() {
        val guard = IpConcurrentOnlineGuard(enabled = true, maxConcurrent = 1)
        val listener = createListener(guard)
        val closedChannel = EmbeddedChannel()
        closedChannel.close().syncUninterruptibly()

        val event = OpenPreLoginEvent(
            uuid = UUID.randomUUID(),
            userName = "Charlie",
            host = "localhost",
            playerIp = "5.6.7.8",
            channel = closedChannel,
        )

        listener.onOpenPreLogin(event)
        assertTrue(event.allow)
        assertEquals(0, guard.currentCount("5.6.7.8"))
    }

    private fun createListener(guard: IpConcurrentOnlineGuard): PreLoginGuardListener {
        val config = SafeConfig()
        val logger = Logger.getLogger("PreLoginGuardListenerTest")
        return PreLoginGuardListener(
            config = config,
            globalRateLimiter = ConnectionRateLimiter(windowSeconds = 10, maxAttempts = 100),
            ipRateLimiter = ConnectionRateLimiter(windowSeconds = 10, maxAttempts = 100),
            strictGlobalRateLimiter = ConnectionRateLimiter(windowSeconds = 10, maxAttempts = 100),
            strictIpRateLimiter = ConnectionRateLimiter(windowSeconds = 10, maxAttempts = 100),
            ipCooldownManager = IpCooldownManager(enabled = false, windowSeconds = 60, triggerAttempts = 3, cooldownSeconds = 60),
            authFailureCooldownManager = IpCooldownManager(enabled = false, windowSeconds = 60, triggerAttempts = 3, cooldownSeconds = 60),
            strictModeController = StrictModeController(enabled = false, windowSeconds = 10, triggerAttempts = 100, recoverAfterSeconds = 60, logger = logger),
            usernameValidator = UsernameValidator(config.username),
            ipConcurrentGuard = guard,
        )
    }
}
