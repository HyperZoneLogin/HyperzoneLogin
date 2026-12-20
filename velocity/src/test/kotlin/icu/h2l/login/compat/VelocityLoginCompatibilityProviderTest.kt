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

import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VelocityLoginCompatibilityProviderTest {

    class FakePlayer

    class OfficialServerStub(
        private val result: Boolean = true,
        private val failure: Throwable? = null,
    ) {
        fun registerConnection(player: FakePlayer): Boolean {
            failure?.let { throw it }
            return result
        }
    }

    class OfficialBoxedServerStub(private val result: Boolean?) {
        fun registerConnection(player: FakePlayer): Boolean? = result
    }

    class CtdRegistryStub(private val finalizeFailure: Throwable? = null) {
        var finalizedPlayer: FakePlayer? = null
        var finalizeCount: Int = 0

        fun finalizeLogin(player: FakePlayer) {
            finalizeFailure?.let { throw it }
            finalizedPlayer = player
            finalizeCount += 1
        }
    }

    class CtdServerStub(
        private val registerResult: CompletableFuture<Boolean>? = CompletableFuture.completedFuture(true),
        private val registry: CtdRegistryStub? = CtdRegistryStub(),
        private val registerSyncFailure: Throwable? = null,
    ) {
        fun registerConnection(player: FakePlayer): CompletableFuture<Boolean>? {
            registerSyncFailure?.let { throw it }
            return registerResult
        }

        fun getPlayerRegistry(): CtdRegistryStub? = registry
    }

    class CtdRawFutureServerStub(private val future: CompletableFuture<Any?>) {
        @Suppress("UNCHECKED_CAST")
        fun registerConnection(player: FakePlayer): CompletableFuture<Boolean> {
            return future as CompletableFuture<Boolean>
        }

        fun getPlayerRegistry(): CtdRegistryStub = CtdRegistryStub()
    }

    class CtdMissingRegistryServerStub {
        fun registerConnection(player: FakePlayer): CompletableFuture<Boolean> {
            return CompletableFuture.completedFuture(true)
        }
    }

    class CtdMissingFinalizeRegistryStub

    class CtdMissingFinalizeServerStub {
        fun registerConnection(player: FakePlayer): CompletableFuture<Boolean> {
            return CompletableFuture.completedFuture(true)
        }

        fun getPlayerRegistry(): CtdMissingFinalizeRegistryStub = CtdMissingFinalizeRegistryStub()
    }

    class CtdWrongFinalizeReturnRegistryStub {
        fun finalizeLogin(player: FakePlayer): Boolean = true
    }

    class CtdWrongFinalizeReturnServerStub {
        fun registerConnection(player: FakePlayer): CompletableFuture<Boolean> {
            return CompletableFuture.completedFuture(true)
        }

        fun getPlayerRegistry(): CtdWrongFinalizeReturnRegistryStub = CtdWrongFinalizeReturnRegistryStub()
    }

    class UnsupportedReturnServerStub {
        fun registerConnection(player: FakePlayer): String = "invalid"
    }

    class MissingRegisterServerStub

    @Test
    fun `official boolean registerConnection works and completeRegisteredLogin is noop`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(OfficialServerStub::class.java, FakePlayer::class.java)
        val player = FakePlayer()

        assertEquals(VelocityLoginRuntimeMode.OFFICIAL, compat.mode)
        assertTrue(compat.registerConnectionAny(OfficialServerStub(result = true), player).join())
        assertFalse(compat.registerConnectionAny(OfficialServerStub(result = false), player).join())
        compat.completeRegisteredLoginAny(OfficialServerStub(), player)
    }

    @Test
    fun `official registerConnection unwraps thrown exception into failed future`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(OfficialServerStub::class.java, FakePlayer::class.java)
        val boom = IllegalStateException("official boom")

        val ex = assertFailsWith<ExecutionException> {
            compat.registerConnectionAny(OfficialServerStub(failure = boom), FakePlayer()).get()
        }
        assertSame(boom, ex.cause)
    }

    @Test
    fun `official boxed registerConnection returning null fails loudly`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(OfficialBoxedServerStub::class.java, FakePlayer::class.java)

        val ex = assertFailsWith<ExecutionException> {
            compat.registerConnectionAny(OfficialBoxedServerStub(result = null), FakePlayer()).get()
        }
        assertTrue(ex.cause is IllegalStateException)
        assertTrue(ex.cause!!.message!!.contains("null"))
    }

    @Test
    fun `ctd async registerConnection and finalizeLogin work`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(CtdServerStub::class.java, FakePlayer::class.java)
        val player = FakePlayer()
        val pending = CompletableFuture<Boolean>()
        val registry = CtdRegistryStub()
        val server = CtdServerStub(registerResult = pending, registry = registry)

        assertEquals(VelocityLoginRuntimeMode.VELOCITY_CTD, compat.mode)
        val resultFuture = compat.registerConnectionAny(server, player)
        assertFalse(resultFuture.isDone)

        pending.complete(true)
        assertTrue(resultFuture.join())

        compat.completeRegisteredLoginAny(server, player)
        assertEquals(1, registry.finalizeCount)
        assertSame(player, registry.finalizedPlayer)
    }

    @Test
    fun `ctd registerConnection propagates async and sync failures`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(CtdServerStub::class.java, FakePlayer::class.java)
        val asyncBoom = IllegalStateException("async boom")
        val asyncEx = assertFailsWith<ExecutionException> {
            compat.registerConnectionAny(
                CtdServerStub(registerResult = CompletableFuture.failedFuture(asyncBoom)),
                FakePlayer(),
            ).get()
        }
        assertSame(asyncBoom, asyncEx.cause)

        val syncBoom = IllegalArgumentException("sync boom")
        val syncEx = assertFailsWith<ExecutionException> {
            compat.registerConnectionAny(
                CtdServerStub(registerSyncFailure = syncBoom),
                FakePlayer(),
            ).get()
        }
        assertSame(syncBoom, syncEx.cause)
    }

    @Test
    fun `ctd registerConnection rejects null future and null completion value`() {
        val ctdCompat = VelocityLoginCompatibilityProvider.resolve(CtdServerStub::class.java, FakePlayer::class.java)
        val nullFutureEx = assertFailsWith<ExecutionException> {
            ctdCompat.registerConnectionAny(CtdServerStub(registerResult = null), FakePlayer()).get()
        }
        assertTrue(nullFutureEx.cause is IllegalStateException)

        val rawCompat = VelocityLoginCompatibilityProvider.resolve(CtdRawFutureServerStub::class.java, FakePlayer::class.java)
        val nullValueEx = assertFailsWith<ExecutionException> {
            rawCompat.registerConnectionAny(CtdRawFutureServerStub(CompletableFuture.completedFuture(null)), FakePlayer()).get()
        }
        assertTrue(nullValueEx.cause is IllegalStateException)
        assertTrue(nullValueEx.cause!!.message!!.contains("null"))
    }

    @Test
    fun `ctd finalizeLogin rejects null registry and unwraps failure`() {
        val compat = VelocityLoginCompatibilityProvider.resolve(CtdServerStub::class.java, FakePlayer::class.java)

        assertFailsWith<IllegalStateException> {
            compat.completeRegisteredLoginAny(CtdServerStub(registry = null), FakePlayer())
        }

        val boom = IllegalStateException("finalize boom")
        val thrown = assertFailsWith<IllegalStateException> {
            compat.completeRegisteredLoginAny(CtdServerStub(registry = CtdRegistryStub(finalizeFailure = boom)), FakePlayer())
        }
        assertSame(boom, thrown)
    }

    @Test
    fun `resolve fails fast for missing or incompatible methods`() {
        assertFailsWith<UnsupportedOperationException> {
            VelocityLoginCompatibilityProvider.resolve(MissingRegisterServerStub::class.java, FakePlayer::class.java)
        }
        assertFailsWith<UnsupportedOperationException> {
            VelocityLoginCompatibilityProvider.resolve(UnsupportedReturnServerStub::class.java, FakePlayer::class.java)
        }
        assertFailsWith<UnsupportedOperationException> {
            VelocityLoginCompatibilityProvider.resolve(CtdMissingRegistryServerStub::class.java, FakePlayer::class.java)
        }
        assertFailsWith<UnsupportedOperationException> {
            VelocityLoginCompatibilityProvider.resolve(CtdMissingFinalizeServerStub::class.java, FakePlayer::class.java)
        }
        assertFailsWith<UnsupportedOperationException> {
            VelocityLoginCompatibilityProvider.resolve(CtdWrongFinalizeReturnServerStub::class.java, FakePlayer::class.java)
        }
    }
}
