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

import icu.h2l.api.HyperZoneApiProvider
import icu.h2l.api.event.config.HZLConfigEvent
import icu.h2l.api.event.config.HZLConfigLoadedEvent
import icu.h2l.api.event.config.HZLConfigUpdatedEvent
import icu.h2l.api.util.ConfigLoader
import org.spongepowered.configurate.CommentedConfigurationNode
import org.spongepowered.configurate.ConfigurationNode
import java.nio.file.Files
import java.nio.file.Path

/**
 * 一个配置文件（或配置段）对应的配置对象。
 *
 * 通过 `@Comment("config.xxx.yyy")` 里的 **Comment id** 来定位、读取与修改对应配置项，
 * 使模块之间能够自由获取和修改彼此的配置，而无需依赖对方模块的类。
 *
 * ── 关键设计 ─────────────────────────────────────────────────────────────
 * - **映射只构建一次**：构造时把默认对象序列化成配置树，遍历树上的注释，得到
 *   `Comment id → 配置键路径` 的映射并缓存；后续按 Comment id 读写都复用该映射；
 * - **类型化值**：`get()` 返回类型化配置对象；`get(commentId)` 返回文件中的原始值，不存在的键返回 null；
 * - **双向同步**：配置变化时调用 [reload] 刷新缓存；通过 [set] 修改值会写回文件；
 * - **线程安全**：写入加锁；
 * - **生命周期事件**：会触发 [HZLConfigEvent] 及其派生事件。
 *
 * 说明：注释（`@Comment`）只在 HOCON 这类支持注释的格式下才会被保留，
 * 因此 Comment id 映射依赖 HOCON（项目默认格式）。
 *
 * @param id 配置 id，用作 [HZLConfigRegistry] 注册键与文件名（`"$id.conf"`）
 * @param dataDirectory 插件数据目录
 * @param defaultProvider 默认配置对象，用于播种与构建映射
 */
class HZLConfig<T : Any>(
    val id: String,
    private val dataDirectory: Path,
    private val defaultProvider: () -> T,
) {
    val fileName = "$id.conf"

    private val type: Class<T> = defaultProvider().javaClass

    /**
     * `Comment id → 配置键路径` 的缓存映射，构造时构建一次。
     */
    private val keyPaths: Map<String, List<String>> = buildKeyPaths()

    private val lock = Any()

    /**
     * 当前配置；首次 [reload] 之前为 null。
     */
    @Volatile
    private var state: LoadedState<T>? = null

    fun isLoaded(): Boolean = state != null

    /**
     * 当前生效的类型化配置；不能在加载之前调用。
     */
    fun get(): T = state?.typed ?: throw IllegalStateException("配置文件 $fileName 尚未加载，请先调用 reload()")

    /**
     * 按 Comment id 读取配置值。
     *
     * @return 标量字段返回对应标量值；对象/列表字段返回原始节点值。未知 id 返回 null。
     */
    fun get(commentId: String): Any? = state?.raw?.get(commentId)

    /**
     * 从磁盘加载配置，成功后触发 [HZLConfigLoadedEvent] 事件。文件不存在时写入默认配置。
     *
     * @throws IllegalStateException 文件无法读取或解析
     */
    fun reload() {
        synchronized(lock) { loadInternal() }
        fire(HZLConfigLoadedEvent(this))
    }

    /**
     * 按 Comment id 修改配置值并写回文件，成功后刷新缓存并触发 [HZLConfigLoadedEvent] 事件。
     *
     * 会在写入前先校验，失败时不影响配置值。
     *
     * @throws IllegalArgumentException Comment id 未知，或新值无效
     * @throws IllegalStateException 文件原有内容无法读取或解析
     */
    fun set(commentId: String, value: Any?) {
        val keyPath = keyPaths[commentId]
            ?: throw IllegalArgumentException("未知 Comment id '$commentId'（配置文件 $fileName）")
        synchronized(lock) {
            val loader = ConfigLoader.buildLoader(dataDirectory.resolve(fileName))
            val node = try {
                loader.load()
            } catch (e: Exception) {
                throw IllegalStateException("加载配置文件 $fileName 失败：${ConfigLoader.errorMessage(e)}", e)
            }
            val original = node.copy()
            try {
                node.node(*keyPath.toTypedArray()).set(value)
                parse(node)
            } catch (e: Exception) {
                val fileError = runCatching { parse(original) }.exceptionOrNull()
                if (fileError != null) {
                    throw IllegalStateException("配置文件 $fileName 无法解析：${fileError.message}", fileError)
                }
                throw IllegalArgumentException("配置项 '$commentId' 的值无效（配置文件 $fileName）：${e.message}", e)
            }
            ConfigLoader.saveNode(loader, node)
            loadInternal()
        }
        fire(HZLConfigLoadedEvent(this))
    }

    /**
     * 是否包含给定 Comment id。
     */
    fun contains(commentId: String): Boolean = commentId in keyPaths

    /**
     * 更新配置文件：读取旧配置、保留有效的键、删除多余键、补齐缺失键为默认值。
     *
     * 用于修复旧配置文件与当前代码 schema 不一致（缺失/多余字段）的问题。
     * 其中 `Map` 类型字段用于用户自定义键，其内容会保持原样不变。
     *
     * 成功后依次触发 [HZLConfigUpdatedEvent] 和 [HZLConfigLoadedEvent] 事件。
     *
     * @throws IllegalStateException 文件无法读取或无法解析
     */
    fun update() {
        synchronized(lock) {
            val path = dataDirectory.resolve(fileName)
            val loader = ConfigLoader.buildLoader(path)
            val oldNode = try {
                loader.load()
            } catch (e: Exception) {
                throw IllegalStateException("加载配置文件 $fileName 失败：${ConfigLoader.errorMessage(e)}", e)
            }

            val newNode = loader.createNode()
            newNode.set(defaultProvider())
            mergeOldValues(newNode, oldNode, ConfigLoader.collectWholeValuePaths(type))
            try {
                parse(newNode)
            } catch (e: Exception) {
                throw IllegalStateException("配置文件 $fileName 无法解析：${e.message}", e)
            }

            ConfigLoader.saveNode(loader, newNode)
            loadInternal()
        }
        fire(HZLConfigUpdatedEvent(this))
        fire(HZLConfigLoadedEvent(this))
    }

    /**
     * 从磁盘加载配置并替换 [state]。
     *
     * 调用方须持有 [lock]，并在释放锁后派发事件。
     */
    private fun loadInternal() {
        val path = dataDirectory.resolve(fileName)
        val loader = ConfigLoader.buildLoader(path)
        val (raw, parsed) = try {
            if (Files.notExists(path)) {
                ConfigLoader.saveNode(loader, loader.createNode().set(defaultProvider()))
            }
            val node = loader.load()
            ConfigLoader.warnSchemaMismatch(path, node, type, defaultProvider)
            buildCache(node) to node.get(type)
        } catch (e: Exception) {
            throw IllegalStateException("加载配置文件 $fileName 失败：${ConfigLoader.errorMessage(e)}", e)
        }
        val typed = parsed ?: throw IllegalStateException("配置文件 $fileName 无法解析为 ${type.simpleName}")
        state = LoadedState(typed, raw)
    }

    /**
     * 把 [node] 解析为配置类型。
     */
    private fun parse(node: ConfigurationNode): T =
        node.get(type) ?: throw IllegalStateException("无法解析为 ${type.simpleName}")

    private fun fire(event: HZLConfigEvent) {
        HyperZoneApiProvider.get().proxy.eventManager.fire(event).join()
    }

    private fun buildCache(node: ConfigurationNode): Map<String, Any> {
        val result = HashMap<String, Any>(keyPaths.size)
        keyPaths.forEach { (commentId, keyPath) ->
            val value = node.node(*keyPath.toTypedArray()).raw()
            if (value != null) {
                result[commentId] = value
            }
        }
        return result
    }

    private fun buildKeyPaths(): Map<String, List<String>> {
        val loader = ConfigLoader.buildLoader(dataDirectory.resolve(fileName))
        val node = loader.createNode()
        node.set(defaultProvider())
        val result = mutableMapOf<String, List<String>>()
        collectComments(node, emptyList(), result)
        return result
    }

    private fun collectComments(node: ConfigurationNode, path: List<String>, result: MutableMap<String, List<String>>) {
        (node as? CommentedConfigurationNode)?.comment()?.trim()?.takeIf { it.isNotEmpty() }?.let { comment ->
            result[comment] = path
        }
        if (node.isMap) {
            node.childrenMap().forEach { (key, child) ->
                collectComments(child, path + key.toString(), result)
            }
        }
    }

    /**
     * 把旧节点的值合并进目标节点：仍存在的键保留旧值，多余键跳过（目标树已含缺失键的默认值）。
     *
     * [wholeValues]（见 [ConfigLoader.collectWholeValuePaths]）里的字段整体保留旧值，不递归。
     */
    private fun mergeOldValues(target: ConfigurationNode, old: ConfigurationNode, wholeValues: Set<List<String>>) {
        if (!target.isMap || !old.isMap) return
        old.childrenMap().forEach { (key, oldChild) ->
            val targetChild = target.node(key.toString())
            if (targetChild.virtual()) return@forEach
            if (oldChild.isMap && targetChild.isMap && ConfigLoader.keyPathOf(targetChild) !in wholeValues) {
                mergeOldValues(targetChild, oldChild, wholeValues)
            } else {
                oldChild.raw()?.let { targetChild.set(it) }
            }
        }
    }

    /**
     * 被加载的配置，包括类型化对象和 `Comment id → 原始值` 映射，用于原子化替换。
     */
    private class LoadedState<T : Any>(val typed: T, val raw: Map<String, Any>)
}
