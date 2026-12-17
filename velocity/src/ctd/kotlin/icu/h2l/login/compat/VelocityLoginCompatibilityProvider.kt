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

package icu.h2l.login.compat

import com.velocitypowered.proxy.VelocityServer
import com.velocitypowered.proxy.connection.client.ConnectedPlayer
import java.util.concurrent.CompletableFuture

/**
 * Velocity-CTD 版本的兼容 Provider。
 *
 * @HZL-COMPAT[26.4]
 * 升级 CTD 时核对 `VelocityServer.registerConnection` 与 `playerRegistry.finalizeLogin`
 * 是否仍存在且语义未变；与 official Provider 的行为差异要保持最小。
 */
internal object VelocityLoginCompatibilityProvider {
    val current: VelocityLoginCompatibility = VelocityCtdLoginCompatibility
}

private object VelocityCtdLoginCompatibility : VelocityLoginCompatibility {
    override fun registerConnection(server: VelocityServer, player: ConnectedPlayer): CompletableFuture<Boolean> {
        return server.registerConnection(player)
    }

    override fun completeRegisteredLogin(server: VelocityServer, player: ConnectedPlayer) {
        server.playerRegistry.finalizeLogin(player)
    }
}

