package app.sweepphoto.analysis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NimaSampleStageTest {

    @Test
    fun workersRunConcurrentlyAndDeliverEveryItem() = runBlocking {
        val executor = Executors.newFixedThreadPool(3)
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val input = Channel<Int>(capacity = 6)
            val output = Channel<Int>(capacity = 6)
            for (i in 1..6) input.send(i)
            input.close()

            val firstWaveBarrier = CountDownLatch(3)
            val active = AtomicInteger()
            val maxActive = AtomicInteger()

            val collected = ArrayList<Int>()
            val stageJob = launch {
                NimaSampleStage.run(
                    input = input,
                    output = output,
                    workers = 3,
                    dispatcher = dispatcher,
                    transform = { item, _ ->
                        val now = active.incrementAndGet()
                        maxActive.updateAndGet { prev -> maxOf(prev, now) }
                        try {
                            firstWaveBarrier.countDown()
                            assertTrue(
                                "expected 3 workers to enter concurrently",
                                firstWaveBarrier.await(5, TimeUnit.SECONDS)
                            )
                            item * 10
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    onFailure = { _, error -> throw error }
                )
            }

            withTimeout(5_000) {
                for (value in output) collected.add(value)
                stageJob.join()
            }

            assertEquals(3, maxActive.get())
            assertEquals(setOf(10, 20, 30, 40, 50, 60), collected.toSet())
            assertEquals(6, collected.size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun perItemFailuresIncludingSecurityExceptionAreIsolated() = runBlocking {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val input = Channel<Int>(capacity = 4)
            val output = Channel<Int>(capacity = 4)
            for (i in 1..4) input.send(i)
            input.close()

            val failures = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Class<out Throwable>>>())
            val results = ArrayList<Int>()

            val stageJob = launch {
                NimaSampleStage.run(
                    input = input,
                    output = output,
                    workers = 2,
                    dispatcher = dispatcher,
                    transform = { item, _ ->
                        when (item) {
                            2 -> throw SecurityException("permission revoked")
                            3 -> throw IOException("corrupt stream")
                            else -> item
                        }
                    },
                    onFailure = { item, error ->
                        failures.add(item to error::class.java)
                    }
                )
            }

            withTimeout(5_000) {
                for (value in output) results.add(value)
                stageJob.join()
            }

            assertEquals(setOf(1, 4), results.toSet())
            assertEquals(
                setOf(2 to SecurityException::class.java, 3 to IOException::class.java),
                failures.toSet()
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationStopsWorkersViaShouldCancelAndClosesOutput() = runBlocking {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val input = Channel<Int>(capacity = 4)
            val output = Channel<Int>(capacity = 4)
            for (i in 1..4) input.send(i)
            input.close()

            val enteredFirstStrip = CompletableDeferred<Unit>()
            val sawCancel = CompletableDeferred<Boolean>()

            val stageJob = launch {
                NimaSampleStage.run(
                    input = input,
                    output = output,
                    workers = 2,
                    dispatcher = dispatcher,
                    transform = { _, shouldCancel ->
                        enteredFirstStrip.complete(Unit)
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!shouldCancel()) {
                            if (System.nanoTime() >= deadline) {
                                sawCancel.complete(false)
                                error("expected shouldCancel to become true")
                            }
                            Thread.sleep(5)
                        }
                        sawCancel.complete(true)
                        throw CancellationException("stopped on shouldCancel")
                    },
                    onFailure = { _, error -> throw error }
                )
            }

            withTimeout(5_000) {
                enteredFirstStrip.await()
                stageJob.cancel()
                stageJob.join()
                assertTrue(sawCancel.await())
                assertTrue(output.receiveCatching().isClosed)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
