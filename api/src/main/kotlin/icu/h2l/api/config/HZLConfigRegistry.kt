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

package icu.h2l.api.config

import icu.h2l.api.log.warn
import java.util.concurrent.ConcurrentHashMap

/**
 * [HZLConfig] 的集中注册表。
 *
 * 配置以 [HZLConfig.id] 注册，之后可通过 `HZLConfigRegistry.get(configId)?.get(commentId)` 访问。
 */
object HZLConfigRegistry {

    private val configs = ConcurrentHashMap<String, HZLConfig<*>>()

    /**
     * 注册一个配置。id 重复会覆盖旧实例。
     */
    fun register(config: HZLConfig<*>) {
        configs[config.id] = config
    }

    /**
     * 注销指定 id 的配置。
     *
     * @return 被移除的实例；不存在则返回 null。
     */
    fun unregister(id: String): HZLConfig<*>? = configs.remove(id)

    /**
     * 按 id 获取配置；不存在返回 null。
     */
    fun get(id: String): HZLConfig<*>? = configs[id]

    /**
     * 重新加载全部已注册配置。
     *
     * 单个配置加载失败时会保留原有值，不影响其他配置。
     */
    fun reloadAll(): BatchResult = forEachConfig("重载") { it.reload() }

    /**
     * 更新全部已注册配置。参见 [HZLConfig.update]。
     */
    fun updateAll(): BatchResult = forEachConfig("更新") { it.update() }

    private inline fun forEachConfig(action: String, block: (HZLConfig<*>) -> Unit): BatchResult {
        val succeeded = mutableListOf<String>()
        val failed = linkedMapOf<String, Throwable>()
        configs.values.forEach { config ->
            runCatching { block(config) }
                .onSuccess { succeeded += config.id }
                .onFailure { throwable ->
                    failed[config.id] = throwable
                    warn { "${action}配置 ${config.id} 失败：${throwable.message}" }
                }
        }
        return BatchResult(succeeded, failed)
    }

    /**
     * [reloadAll] / [updateAll] 的结果。
     *
     * @property succeeded 成功的配置 id
     * @property failed 失败的配置 id 及其异常
     */
    data class BatchResult(
        val succeeded: List<String>,
        val failed: Map<String, Throwable>,
    )
}
