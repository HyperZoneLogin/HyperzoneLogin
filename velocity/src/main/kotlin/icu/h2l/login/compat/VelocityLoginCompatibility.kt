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
 * 官方 Velocity 与 Velocity-CTD 的登录/注册兼容差异入口。
 *
 * @HZL-COMPAT[26.4]
 * 升级任意一方（或两者版本不一致）时，检查 official / ctd 两个 Provider 是否都仍存在、
 * 签名是否变化、CTD 的 `registerConnection` / 身份锁收尾语义是否与官方一致。
 */
internal interface VelocityLoginCompatibility {
    fun registerConnection(server: VelocityServer, player: ConnectedPlayer): CompletableFuture<Boolean>

    fun completeRegisteredLogin(server: VelocityServer, player: ConnectedPlayer)
}

