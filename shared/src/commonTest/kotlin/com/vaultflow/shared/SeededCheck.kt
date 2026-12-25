package com.vaultflow.shared

import io.kotest.property.Arb
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.next

/**
 * Runs [iterations] deterministic property checks using Kotest's [RandomSource.seeded].
 * Avoids `@ExperimentalKotest` `PropTestConfig` opt-in while guaranteeing that the printed
 * seed reproduces the exact sequence of generated values.
 */
internal suspend fun <A> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    property: suspend (A) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs))
    }
}

internal suspend fun <A, B> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    genB: Arb<B>,
    property: suspend (A, B) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs), genB.next(rs))
    }
}

internal suspend fun <A, B, C> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    genB: Arb<B>,
    genC: Arb<C>,
    property: suspend (A, B, C) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs), genB.next(rs), genC.next(rs))
    }
}

internal suspend fun <A, B, C, D, E> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    genB: Arb<B>,
    genC: Arb<C>,
    genD: Arb<D>,
    genE: Arb<E>,
    property: suspend (A, B, C, D, E) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs), genB.next(rs), genC.next(rs), genD.next(rs), genE.next(rs))
    }
}

internal suspend fun <A, B, C, D, E, F> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    genB: Arb<B>,
    genC: Arb<C>,
    genD: Arb<D>,
    genE: Arb<E>,
    genF: Arb<F>,
    property: suspend (A, B, C, D, E, F) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs), genB.next(rs), genC.next(rs), genD.next(rs), genE.next(rs), genF.next(rs))
    }
}

internal suspend fun <A, B, C, D, E, F, G> seededCheckAll(
    iterations: Int,
    seed: Long,
    genA: Arb<A>,
    genB: Arb<B>,
    genC: Arb<C>,
    genD: Arb<D>,
    genE: Arb<E>,
    genF: Arb<F>,
    genG: Arb<G>,
    property: suspend (A, B, C, D, E, F, G) -> Unit,
) {
    val rs = RandomSource.seeded(seed)
    repeat(iterations) {
        property(genA.next(rs), genB.next(rs), genC.next(rs), genD.next(rs), genE.next(rs), genF.next(rs), genG.next(rs))
    }
}
