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

package icu.h2l.login.auth.offline

import icu.h2l.api.db.HyperZoneDatabaseManager
import icu.h2l.api.db.InGameProfileCandidate
import icu.h2l.api.db.table.UserTable
import icu.h2l.api.event.profile.InGameProfileLookupEvent
import icu.h2l.api.profile.HyperZoneUserService
import icu.h2l.login.auth.offline.api.db.OfflineAuthTable
import icu.h2l.login.auth.offline.config.AuthOfflineConfigLoader
import icu.h2l.login.auth.offline.db.OfflineAuthRepository
import icu.h2l.login.auth.offline.util.ExtraUuidUtils
import io.mockk.every
import io.mockk.mockk
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.*

class OfflineProfileLookupListenerTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var database: Database
    private lateinit var offlineAuthTable: OfflineAuthTable
    private lateinit var repository: OfflineAuthRepository
    private lateinit var userService: HyperZoneUserService
    private lateinit var listener: OfflineProfileLookupListener

    @BeforeEach
    fun setUp() {
        AuthOfflineConfigLoader.load(tempDir)

        database = Database.connect(
            url = "jdbc:h2:mem:${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver"
        )
        val userTable = UserTable()
        offlineAuthTable = OfflineAuthTable("", userTable)
        val databaseManager = object : HyperZoneDatabaseManager {
            override val tablePrefix: String = ""

            override fun <T> executeTransaction(statement: () -> T): T {
                return transaction(database) { statement() }
            }
        }
        transaction(database) {
            SchemaUtils.create(userTable, offlineAuthTable)
            userTable.insert {
                it[userTable.id] = USER_UUID
            }
        }

        repository = OfflineAuthRepository(databaseManager, offlineAuthTable)
        userService = mockk()
        listener = OfflineProfileLookupListener(repository, userService)
    }

    @AfterEach
    fun tearDown() {
        AuthOfflineConfigLoader::class.java.getDeclaredField("config").apply {
            isAccessible = true
        }.set(AuthOfflineConfigLoader, null)
    }

    @Test
    fun `candidate uses display name and its hzl uuid when passthrough is disabled`() {
        AuthOfflineConfigLoader.getConfig().main.passOfflineUuidToProfileResolve = false
        every { userService.defaultGameUuid(USERNAME) } returns HZL_UUID
        createEntry()

        val candidate = lookup()

        assertEquals(USERNAME, candidate.name)
        assertEquals(HZL_UUID, candidate.uuid)
        assertEquals(NORMALIZED_NAME, candidate.channelAccountId)
    }

    @Test
    fun `candidate uses display name and lowercase offline uuid when passthrough is enabled`() {
        AuthOfflineConfigLoader.getConfig().main.passOfflineUuidToProfileResolve = true
        createEntry()

        val candidate = lookup()

        assertEquals(USERNAME, candidate.name)
        assertEquals(ExtraUuidUtils.getNormalOfflineUUID(NORMALIZED_NAME), candidate.uuid)
        assertEquals(NORMALIZED_NAME, candidate.channelAccountId)
    }

    @Test
    fun `candidate falls back to stored lowercase name when display name is missing`() {
        AuthOfflineConfigLoader.getConfig().main.passOfflineUuidToProfileResolve = false
        every { userService.defaultGameUuid(NORMALIZED_NAME) } returns LEGACY_HZL_UUID
        transaction(database) {
            offlineAuthTable.insert {
                it[name] = NORMALIZED_NAME
                it[passwordHash] = "existing-hash"
                it[hashFormat] = "sha256"
                it[userUUID] = USER_UUID
            }
        }

        val candidate = lookup()

        assertEquals(NORMALIZED_NAME, candidate.name)
        assertEquals(LEGACY_HZL_UUID, candidate.uuid)
        assertEquals(NORMALIZED_NAME, candidate.channelAccountId)
    }

    private fun createEntry() {
        assertTrue(
            repository.create(
                name = NORMALIZED_NAME,
                originalName = USERNAME,
                passwordHash = "existing-hash",
                hashFormat = "sha256",
                userUUID = USER_UUID
            )
        )
    }

    private fun lookup(): InGameProfileCandidate {
        val event = InGameProfileLookupEvent(USER_UUID)
        listener.onProfileChannelLookup(event)
        return event.candidates().single()
    }

    companion object {
        private const val USERNAME = "Alice"
        private const val NORMALIZED_NAME = "alice"
        private val USER_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        private val HZL_UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        private val LEGACY_HZL_UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
    }
}
