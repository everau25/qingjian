/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.pbt

import io.kotest.common.ExperimentalKotest
import io.kotest.property.EdgeConfig
import io.kotest.property.PropTestConfig
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Shared Kotest Property-Based Testing harness consumed by `:core`, `:domain`, and `:app`.
 *
 * Configuration properties (forwarded by Gradle test tasks):
 * - `-Dpbt.iterations=<Int>`: default `150` for fast deterministic local gates; pre-release uses `500..1500`.
 * - `-Dpbt.seed=<Long|random>`: omits/defaults to a deterministic per-test SHA-256 hash of `(className, methodName)`;
 *   pass `random` for randomized fuzz sweeps, or a specific `<Long>` to replay any counterexample.
 */
object PbtConfig {
    const val DEFAULT_ITERATIONS: Int = 150
    const val DEFAULT_EDGE_PROBABILITY: Double = 0.08
    private const val PROP_ITERATIONS = "pbt.iterations"
    private const val PROP_SEED = "pbt.seed"

    fun iterations(override: Int? = null): Int {
        val fromProp = System.getProperty(PROP_ITERATIONS)?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        return fromProp ?: override ?: DEFAULT_ITERATIONS
    }

    fun deterministicSeed(className: String, methodName: String): Long {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$className#$methodName".toByteArray(Charsets.UTF_8))
        return ByteBuffer.wrap(digest, 0, Long.SIZE_BYTES).long
    }

    fun resolveSeed(className: String, methodName: String): Long {
        val raw = System.getProperty(PROP_SEED)?.trim()
        return when {
            raw.isNullOrEmpty() -> deterministicSeed(className, methodName)
            raw.equals("random", ignoreCase = true) -> Random.nextLong()
            else -> raw.toLongOrNull() ?: deterministicSeed(className, methodName)
        }
    }

    @OptIn(ExperimentalKotest::class)
    fun configFor(
        className: String,
        methodName: String,
        iterations: Int? = null,
        edgeProbability: Double = DEFAULT_EDGE_PROBABILITY,
    ): PropTestConfig = PropTestConfig(
        seed = resolveSeed(className, methodName),
        iterations = iterations(iterations),
        edgeConfig = EdgeConfig(edgecasesGenerationProbability = edgeProbability),
    )
}

/**
 * Runs a Kotest property test inside JUnit 4 [runBlocking] with deterministic per-test seeding
 * and structured failure reporting carrying the exact [bugId] and reproducible `seed`.
 */
fun runBugProperty(
    bugId: String,
    testName: String,
    iterations: Int? = null,
    edgeProbability: Double = PbtConfig.DEFAULT_EDGE_PROBABILITY,
    callerClassName: String = inferCallerClassName(),
    block: suspend (PropTestConfig) -> Unit,
) {
    val config = PbtConfig.configFor(
        className = callerClassName,
        methodName = "$bugId::$testName",
        iterations = iterations,
        edgeProbability = edgeProbability,
    )
    try {
        runBlocking { block(config) }
    } catch (t: Throwable) {
        val replay = "-Dpbt.seed=${config.seed} -Dpbt.iterations=${config.iterations}"
        throw AssertionError(
            "[$bugId] $testName failed (seed=${config.seed}, iterations=${config.iterations}, replay: $replay): ${t.message}",
            t,
        )
    }
}

/**
 * Suspend variant of [runBugProperty] for tests that run inside `kotlinx.coroutines.test.runTest`.
 */
suspend fun runBugPropertySuspend(
    bugId: String,
    testName: String,
    iterations: Int? = null,
    edgeProbability: Double = PbtConfig.DEFAULT_EDGE_PROBABILITY,
    callerClassName: String = inferCallerClassName(),
    block: suspend (PropTestConfig) -> Unit,
) {
    val config = PbtConfig.configFor(
        className = callerClassName,
        methodName = "$bugId::$testName",
        iterations = iterations,
        edgeProbability = edgeProbability,
    )
    try {
        block(config)
    } catch (t: Throwable) {
        val replay = "-Dpbt.seed=${config.seed} -Dpbt.iterations=${config.iterations}"
        throw AssertionError(
            "[$bugId] $testName failed (seed=${config.seed}, iterations=${config.iterations}, replay: $replay): ${t.message}",
            t,
        )
    }
}

private fun inferCallerClassName(): String {
    val stack = Thread.currentThread().stackTrace
    return stack.firstOrNull { frame ->
        val cls = frame.className
        cls != Thread::class.java.name &&
            !cls.startsWith("com.evenau25.qingjian.pbt.PbtConfig")
    }?.className ?: "UnknownPbtTest"
}
