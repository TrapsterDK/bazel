// Copyright 2020 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.worker;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static com.google.devtools.build.lib.worker.WorkerTestUtils.createWorkerKey;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.devtools.build.lib.clock.BlazeClock;
import com.google.devtools.build.lib.metrics.CgroupsInfoCollector;
import com.google.devtools.build.lib.metrics.PsInfoCollector;
import com.google.devtools.build.lib.testutil.ManualClock;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.lib.worker.WorkerProcessStatus.Status;
import com.google.devtools.common.options.Options;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests WorkerPool. */
@RunWith(JUnit4.class)
public class WorkerPoolTest {

  public static final FileSystem fileSystem =
      new InMemoryFileSystem(BlazeClock.instance(), DigestHashFunction.SHA256);

  private int workerIds = 1;

  private WorkerPool workerPool;
  private WorkerFactory factoryMock;

  private static final WorkerOptions options = Options.getDefaults(WorkerOptions.class);

  private static class TestWorker extends SingleplexWorker {
    TestWorker(
        WorkerKey workerKey, int workerId, Path workDir, Path logFile, WorkerOptions options) {
      super(workerKey, workerId, workDir, logFile, options, null);
    }
  }

  @Before
  public void setUp() throws Exception {
    factoryMock = spy(new WorkerFactory(fileSystem.getPath("/outputbase/bazel-workers"), options));
    workerPool =
        new WorkerPoolImpl(
            factoryMock,
            new WorkerPoolConfig(
                /* workerMaxInstances= */ ImmutableList.of(Maps.immutableEntry("mnem", 2)),
                /* workerMaxMultiplexInstances= */ ImmutableList.of(
                    Maps.immutableEntry("mnem", 2))));
    answerCreate();
    doAnswer(
            args -> {
              Worker worker = args.getArgument(1);
              return worker.getStatus().isValid();
            })
        .when(factoryMock)
        .validateWorker(any(), any());
    doAnswer(
            args -> {
              Worker worker = args.getArgument(1);
              worker.destroy();
              return null;
            })
        .when(factoryMock)
        .destroyWorker(any(), any());
  }

  private void answerCreate() throws Exception {
    doAnswer(
            arg ->
                new TestWorker(
                    arg.getArgument(0),
                    workerIds++,
                    fileSystem.getPath("/workDir"),
                    fileSystem.getPath("/logDir"),
                    options))
        .when(factoryMock)
        .create(any());
  }

  @Test
  public void testBorrow_createsWhenNeeded() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    assertThat(worker1.getWorkerId()).isEqualTo(1);
    assertThat(worker2.getWorkerId()).isEqualTo(2);
    verify(factoryMock, times(2)).create(workerKey);
  }

  @Test
  public void testBorrow_reusesWhenPossible() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    workerPool.returnWorker(workerKey, worker1);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    assertThat(worker1).isSameInstanceAs(worker2);
    verify(factoryMock).create(workerKey);
  }

  @Test
  public void testBorrow_nonSpecifiedKey() throws Exception {
    WorkerKey workerKey1 = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey1);
    Worker worker1a = workerPool.borrowWorker(workerKey1);
    assertThat(worker1.getWorkerId()).isEqualTo(1);
    assertThat(worker1a.getWorkerId()).isEqualTo(2);
    WorkerKey workerKey2 = createWorkerKey(fileSystem, "other", false);
    Worker worker2 = workerPool.borrowWorker(workerKey2);
    assertThat(worker2.getWorkerId()).isEqualTo(3);
    verify(factoryMock, times(2)).create(workerKey1);
    verify(factoryMock).create(workerKey2);
  }

  @Test
  public void testBorrow_pooledByKey() throws Exception {
    WorkerKey workerKey1 = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey1);
    Worker worker1a = workerPool.borrowWorker(workerKey1);
    assertThat(worker1.getWorkerId()).isEqualTo(1);
    assertThat(worker1a.getWorkerId()).isEqualTo(2);
    WorkerKey workerKey2 = createWorkerKey(fileSystem, "mnem", false, "arg1");
    Worker worker2 = workerPool.borrowWorker(workerKey2);
    assertThat(worker2.getWorkerId()).isEqualTo(3);
    verify(factoryMock, times(2)).create(workerKey1);
    verify(factoryMock).create(workerKey2);
  }

  @Test
  public void testBorrow_separateMultiplexWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    assertThat(worker1.getWorkerId()).isEqualTo(1);
    workerPool.returnWorker(workerKey, worker1);

    WorkerKey multiplexKey = createWorkerKey(fileSystem, "mnem", true);
    Worker multiplexWorker1 = workerPool.borrowWorker(multiplexKey);
    Worker multiplexWorker2 = workerPool.borrowWorker(multiplexKey);
    Worker worker1a = workerPool.borrowWorker(workerKey);

    assertThat(multiplexWorker1.getWorkerId()).isEqualTo(2);
    assertThat(multiplexWorker2.getWorkerId()).isEqualTo(3);
    assertThat(worker1a.getWorkerId()).isEqualTo(1);

    verify(factoryMock).create(workerKey);
    verify(factoryMock, times(2)).create(multiplexKey);
  }

  @Test
  public void testBorrow_doomedWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);

    worker1.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);

    assertThat(worker1.getStatus().isKilled()).isFalse();
    assertThat(worker2.getStatus().isKilled()).isFalse();

    workerPool.returnWorker(workerKey, worker1);

    assertThat(worker1.getStatus().isKilled()).isTrue();
    assertThat(worker2.getStatus().isKilled()).isFalse();
  }

  @Test
  public void testBorrow_blocksWhenUnavailable() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker unused1 = workerPool.borrowWorker(workerKey);
    Worker unused2 = workerPool.borrowWorker(workerKey);
    TestThread blockedBorrowThread =
        new TestThread(
            () -> {
              Worker unused = workerPool.borrowWorker(workerKey);
            });
    blockedBorrowThread.start();

    AssertionError e =
        assertThrows(AssertionError.class, () -> blockedBorrowThread.joinAndAssertState(1000));
    assertThat(e).hasCauseThat().hasMessageThat().contains("is still alive");
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(2);
  }

  @Test
  public void testBorrow_blockedThread_getsReturnedWorker() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker unused2 = workerPool.borrowWorker(workerKey);
    TestThread blockedBorrowThread =
        new TestThread(
            () -> {
              // This blocks until worker1 returns its object.
              Worker worker = workerPool.borrowWorker(workerKey);
              assertThat(worker).isSameInstanceAs(worker1);
            });
    blockedBorrowThread.start();

    // We want to 3rd borrow to be blocked for some time.
    Thread.sleep(500);
    workerPool.returnWorker(worker1.getWorkerKey(), worker1);

    blockedBorrowThread.joinAndAssertState(10000);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(2);
  }

  @Test
  public void testBorrow_blockedThread_createsWorkerWhenInvalidated() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker unused2 = workerPool.borrowWorker(workerKey);
    TestThread blockedBorrowThread =
        new TestThread(
            () -> {
              Worker worker = workerPool.borrowWorker(workerKey);
              // Create a new worker instead.
              assertThat(worker.getWorkerId()).isEqualTo(3);
            });
    blockedBorrowThread.start();

    // We want to 3rd borrow to be blocked for some time.
    Thread.sleep(500);
    workerPool.invalidateWorker(worker1);

    blockedBorrowThread.joinAndAssertState(10000);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(2);
  }

  @Test
  public void testBorrow_blockedThread_remainsBlockedWhenInvalidatedAndShrunk() throws Exception {
    assumeTrue(workerPool instanceof WorkerPoolImpl);
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker unused2 = workerPool.borrowWorker(workerKey);
    TestThread blockedBorrowThread =
        new TestThread(
            () -> {
              Worker unused = workerPool.borrowWorker(workerKey);
            });
    blockedBorrowThread.start();

    // There's no need to wait here as it doesn't matter whether #invalidateObject gets called
    // before or after the 3rd #borrowObject, the pool would not have the quota and borrowing will
    // still get blocked.
    worker1.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
    workerPool.invalidateWorker(worker1);

    AssertionError e =
        assertThrows(AssertionError.class, () -> blockedBorrowThread.joinAndAssertState(1000));
    assertThat(e).hasCauseThat().hasMessageThat().contains("is still alive");
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(1);
  }

  @Test
  public void testBorrow_failedCreationKeepsNoQuota() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    IOException failure = new IOException("disk full");
    doThrow(failure).doThrow(failure).doCallRealMethod().when(factoryMock).create(any());

    // As many as the pool has places.
    assertThrows(IOException.class, () -> workerPool.borrowWorker(workerKey));
    assertThrows(IOException.class, () -> workerPool.borrowWorker(workerKey));

    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
    assertThat(workerPool.hasAvailableQuota(workerKey, /* availableMemoryMb= */ 0)).isTrue();
    assertThat(workerPool.borrowWorker(workerKey)).isNotNull();
  }

  @Test
  public void testBorrow_failedCreationGivesQuotaToBlockedThread() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker unused2 = workerPool.borrowWorker(workerKey);
    TestThread failing =
        new TestThread(
            () -> assertThrows(IOException.class, () -> workerPool.borrowWorker(workerKey)));
    failing.start();
    waitUntilBlocked(failing);
    TestThread blocked =
        new TestThread(() -> assertThat(workerPool.borrowWorker(workerKey)).isNotNull());
    blocked.start();
    waitUntilBlocked(blocked);
    doThrow(new IOException("disk full")).doCallRealMethod().when(factoryMock).create(any());

    workerPool.invalidateWorker(worker1);

    failing.joinAndAssertState(10000);
    blocked.joinAndAssertState(10000);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(2);
  }

  private static void waitUntilBlocked(Thread thread) {
    while (thread.getState() != Thread.State.WAITING) {
      Thread.yield();
    }
  }

  @Test
  public void testEvict_evictsIdleWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    workerPool.returnWorker(workerKey, worker1);
    workerPool.returnWorker(workerKey, worker2);
    ImmutableSet<Integer> evicted =
        workerPool.evictWorkers(ImmutableSet.of(worker1.getWorkerId(), worker2.getWorkerId()));
    assertThat(evicted).containsExactly(worker1.getWorkerId(), worker2.getWorkerId());
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
  }

  @Test
  public void testEvict_doesNotEvictActiveWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    workerPool.returnWorker(workerKey, worker1);
    ImmutableSet<Integer> evicted =
        workerPool.evictWorkers(ImmutableSet.of(worker1.getWorkerId(), worker2.getWorkerId()));
    // Worker2 does not get evicted because it is still active.
    assertThat(evicted).containsExactly(worker1.getWorkerId());
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(1);
  }

  @Test
  public void testGetIdleWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);

    assertThat(workerPool.getIdleWorkers()).isEmpty();
    workerPool.returnWorker(workerKey, worker1);
    workerPool.returnWorker(workerKey, worker2);

    assertThat(workerPool.getIdleWorkers())
        .containsExactly(worker1.getWorkerId(), worker2.getWorkerId());
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
  }

  @Test
  public void testShrinkingPool_doesNotShrinkBelowOneWorker() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(2);

    Worker worker1 = workerPool.borrowWorker(workerKey);
    // Shrink the worker pool by 1.
    worker1.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
    workerPool.returnWorker(workerKey, worker1);
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(1);

    Worker worker2 = workerPool.borrowWorker(workerKey);
    // Attempt to shrink the pool again.
    worker2.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
    workerPool.returnWorker(workerKey, worker2);
    // It should not be shrunk below 1.
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(1);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
  }

  @Test
  public void testGetNumActive() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(2);
    workerPool.returnWorker(workerKey, worker1);
    workerPool.returnWorker(workerKey, worker2);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
  }

  @Test
  public void testReset_removesPreviouslyShrunkValues() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(2);

    Worker worker1 = workerPool.borrowWorker(workerKey);
    // Shrink the worker pool by 1.
    worker1.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
    workerPool.returnWorker(workerKey, worker1);
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(1);

    workerPool.reset(/* totalMemoryLimitMb= */ 0);
    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(2);
  }

  @Test
  public void testClose_destroysWorkers() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker1 = workerPool.borrowWorker(workerKey);
    Worker worker2 = workerPool.borrowWorker(workerKey);
    workerPool.returnWorker(workerKey, worker1);
    workerPool.returnWorker(workerKey, worker2);
    workerPool.close();
    verify(factoryMock).destroyWorker(workerKey, worker1);
    verify(factoryMock).destroyWorker(workerKey, worker2);
  }

  @Test
  public void testReturn_exitedWorkerDoesNotShrinkPool() throws Exception {
    WorkerKey workerKey = createWorkerKey(fileSystem, "mnem", false);
    Worker worker = workerPool.borrowWorker(workerKey);
    worker.getStatus().maybeUpdateStatus(Status.KILLED_UNKNOWN);

    workerPool.returnWorker(workerKey, worker);

    assertThat(workerPool.getMaxTotalPerKey(workerKey)).isEqualTo(2);
    assertThat(workerPool.getNumActive(workerKey)).isEqualTo(0);
  }

  @Test
  public void testAutoSize_startsFourWorkersBeforeAnyRequestFinished() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();

    assertThat(pool.borrowAll(100)).hasSize(4);
    pool.clock.advanceMillis(1000000);
    assertThat(pool.borrowAll(100)).isEmpty();
  }

  @Test
  public void testAutoSize_growsAfterWaitingAsLongAsAverageFirstRequest() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowAll(100);
    pool.clock.advanceMillis(3000);
    pool.pool.returnWorker(pool.key, workers.get(0));
    // Requests have been blocked for 3 seconds, as long as the only first request took.
    List<Worker> next = pool.borrowAll(100);
    assertThat(next).hasSize(2);
    assertThat(next).contains(workers.get(0));

    // The average is now 4 seconds, and starting a worker restarted the time.
    pool.clock.advanceMillis(2000);
    pool.pool.returnWorker(pool.key, workers.get(1));
    assertThat(pool.borrowAll(100)).containsExactly(workers.get(1));
    pool.clock.advanceMillis(1999);
    // The time doesn't pass faster if many requests wait.
    for (int i = 0; i < 1000; i++) {
      assertThat(pool.hasQuota()).isFalse();
    }
    pool.clock.advanceMillis(1);
    assertThat(pool.borrowAll(100)).hasSize(1);
    assertThat(pool.pool.getNumActive(pool.key)).isEqualTo(6);
  }

  @Test
  public void testAutoSize_timeWithoutBlockedRequestsDoesNotCount() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowAll(100);
    pool.clock.advanceMillis(3000);
    // Nothing asks after the first one, so nothing is blocked any more.
    for (Worker worker : workers) {
      pool.pool.returnWorker(pool.key, worker);
    }
    pool.clock.advanceMillis(1000000);

    assertThat(pool.borrowAll(100)).containsExactlyElementsIn(workers);
    pool.clock.advanceMillis(2999);
    assertThat(pool.borrowAll(100)).isEmpty();
    pool.clock.advanceMillis(1);
    assertThat(pool.borrowAll(100)).hasSize(1);
  }

  @Test
  public void testAutoSize_longRequests_growsPastFour() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();

    // With a fixed limit of 4 workers, this takes 103 seconds.
    pool.run(/* requests= */ 40, /* startMillis= */ 3000, /* requestMillis= */ 10000);

    assertThat(pool.clock.currentTimeMillis() - pool.startMillis).isLessThan(103000);
  }

  @Test
  public void testAutoSize_explicitLimitWins() throws Exception {
    AutoSizedPool pool = new AutoSizedPool(Maps.immutableEntry("", 3));

    assertThat(pool.borrowAll(100)).hasSize(3);
    pool.clock.advanceMillis(1000000);
    assertThat(pool.borrowAll(100)).isEmpty();
  }

  @Test
  public void testAutoSize_autoForMnemonicOverridesExplicitDefault() throws Exception {
    AutoSizedPool pool =
        new AutoSizedPool(Maps.immutableEntry("", 3), Maps.immutableEntry("auto", null));

    assertThat(pool.run(/* requests= */ 470, /* startMillis= */ 5, /* requestMillis= */ 50))
        .isGreaterThan(4);
  }

  @Test
  public void testAutoSize_exitedWorkerDoesNotLimitGrowth() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowAll(100);
    pool.clock.advanceMillis(3000);
    pool.pool.returnWorker(pool.key, workers.get(0));
    workers.get(1).getStatus().maybeUpdateStatus(Status.KILLED_UNKNOWN);
    pool.pool.returnWorker(pool.key, workers.get(1));

    assertThat(pool.borrowAll(100)).hasSize(2);
    pool.clock.advanceMillis(3000);
    assertThat(pool.borrowAll(100)).hasSize(1);
  }

  @Test
  public void testAutoSize_evictionStopsGrowthUntilReset() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowFive();

    workers.get(0).getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
    pool.pool.returnWorker(pool.key, workers.get(0));
    pool.pool.returnWorker(pool.key, workers.get(1));

    // Four workers are left, one of them idle.
    assertThat(pool.borrowAll(100)).containsExactly(workers.get(1));
    pool.clock.advanceMillis(1000000);
    assertThat(pool.borrowAll(100)).isEmpty();

    pool.pool.reset(/* totalMemoryLimitMb= */ 0);
    assertThat(pool.borrowAll(100)).isEmpty();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.borrowAll(100)).hasSize(1);
  }

  @Test
  public void testAutoSize_growsAgainAfterEvictionOfIdleWorkersIfMemoryAllows() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    pool.setMemory(workers.get(0), /* memoryMb= */ 120);
    for (Worker worker : workers.subList(0, 3)) {
      pool.pool.returnWorker(pool.key, worker);
    }
    assertThat(pool.pool.evictWorkers(pool.pool.getIdleWorkers())).hasSize(3);
    for (Worker worker : workers.subList(0, 3)) {
      worker.getStatus().setKilled();
    }

    // Seven are left. Eight workers of 120 MB fit in 1000 MB, but nine don't, although the
    // remaining ones only use 100 MB.
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isTrue();
    pool.setMemory(pool.pool.borrowWorker(pool.key), /* memoryMb= */ 100);
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isFalse();

    // The next build only goes by the workers that still run.
    pool.pool.reset(/* totalMemoryLimitMb= */ 0);
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isTrue();
  }

  @Test
  public void testAutoSize_extraWorkersMakeRoom_growsOnlyAsFarAsEvictedOnesFit() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    pool.setMemory(workers.get(0), /* memoryMb= */ 120);
    for (Worker worker : workers.subList(0, 3)) {
      pool.pool.returnWorker(pool.key, worker);
    }
    // Ten workers of 120 MB use 1200 MB, and seven use 840 MB.
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 850);
    assertThat(pool.pool.getIdleWorkers()).isEmpty();
    pool.pool.destroyEvictedWorkers();
    for (Worker worker : workers.subList(0, 3)) {
      worker.getStatus().setKilled();
    }

    // Eight workers of 120 MB fit in 1000 MB, but nine don't, although the remaining ones only use
    // 100 MB.
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isTrue();
    pool.setMemory(pool.pool.borrowWorker(pool.key), /* memoryMb= */ 100);
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isFalse();
  }

  @Test
  public void testAutoSize_totalWorkerMemoryLimitReplacesAvailableMemory() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    pool.pool.reset(/* totalMemoryLimitMb= */ 1200);

    // Ten workers use 1000 MB, which leaves room for one more until 1200 * 1000 KB.
    assertThat(pool.pool.hasAvailableQuota(pool.key, /* availableMemoryMb= */ 0)).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.pool.hasAvailableQuota(pool.key, /* availableMemoryMb= */ 0)).isTrue();
    pool.setMemory(pool.pool.borrowWorker(pool.key), /* memoryMb= */ 100);
    assertThat(pool.pool.hasAvailableQuota(pool.key, /* availableMemoryMb= */ 1000000)).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.pool.hasAvailableQuota(pool.key, /* availableMemoryMb= */ 1000000)).isFalse();

    for (Worker worker : workers) {
      pool.pool.returnWorker(pool.key, worker);
    }
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 0);
    assertThat(pool.pool.getIdleWorkers()).hasSize(10);
  }

  @Test
  public void testAutoSize_growsOnlyIfWorkerFitsInMemory() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowAll(100);
    pool.measuresMemory = false;
    pool.setMemory(workers.get(0), /* memoryMb= */ 300);
    pool.clock.advanceMillis(3000);
    pool.pool.returnWorker(pool.key, workers.get(0));

    // Five workers of 300 MB don't fit in 1000 MB.
    assertThat(pool.borrowAll(100)).containsExactly(workers.get(0));
    pool.setMemory(workers.get(0), /* memoryMb= */ 200);
    // The memory is looked at again after the same time.
    pool.clock.advanceMillis(2999);
    assertThat(pool.borrowAll(100)).isEmpty();
    pool.clock.advanceMillis(1);
    assertThat(pool.borrowAll(100)).hasSize(1);
  }

  @Test
  public void testAutoSize_idleWorkersAboveFourMakeRoom() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    // Active workers are never evicted.
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 0);
    assertThat(pool.pool.getNumActive(pool.key)).isEqualTo(10);
    for (Worker worker : workers) {
      pool.pool.returnWorker(pool.key, worker);
    }

    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 1000);
    assertThat(pool.pool.getIdleWorkers()).hasSize(10);
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 700);
    // The first three still run, but don't count twice.
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 700);

    // The ones that were used last stay.
    assertThat(pool.pool.getIdleWorkers())
        .containsExactlyElementsIn(
            workers.subList(3, 10).stream().map(Worker::getWorkerId).toList());
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 0);
    assertThat(pool.pool.getIdleWorkers()).hasSize(4);
  }

  @Test
  public void testAutoSize_evictedWorkersCountUntilDestroyed() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    pool.pool.returnWorker(pool.key, workers.get(0));
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 900);
    verify(factoryMock, never()).destroyWorker(any(), any());

    // There is room for ten workers, and the evicted one still runs.
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isFalse();
    pool.pool.destroyEvictedWorkers();
    verify(factoryMock).destroyWorker(pool.key, workers.get(0));
    workers.get(0).getStatus().setKilled();
    pool.clock.advanceMillis(1000000);

    assertThat(pool.hasQuota()).isTrue();
  }

  @Test
  public void testAutoSize_unregisteredWorkersCountDespiteEvictedOnes() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowTen();
    for (Worker worker : workers.subList(0, 6)) {
      pool.pool.returnWorker(pool.key, worker);
    }
    // Six of the ten are evicted, and only the four active ones stay.
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 0);
    assertThat(pool.pool.getIdleWorkers()).isEmpty();
    // Two of the evicted ones exit.
    workers.get(0).getStatus().setKilled();
    workers.get(1).getStatus().setKilled();
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);

    // Eight run, and there is room for ten.
    assertThat(pool.hasQuota()).isTrue();
    var unused1 = pool.pool.borrowWorker(pool.key);
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isTrue();
    var unused2 = pool.pool.borrowWorker(pool.key);
    assertThat(pool.hasQuota()).isFalse();
    pool.clock.advanceMillis(1000000);
    assertThat(pool.hasQuota()).isFalse();
  }

  @Test
  public void testAutoSize_memoryIsNotAddedUpWithoutExtraWorkers() throws Exception {
    WorkerProcessMetricsCollector collector = mock(WorkerProcessMetricsCollector.class);
    WorkerPool pool =
        new WorkerPoolImpl(
            factoryMock,
            new WorkerPoolConfig(ImmutableList.of(), ImmutableList.of()),
            new ManualClock(),
            collector);
    WorkerKey key = createWorkerKey(fileSystem, "auto", /* multiplex= */ false);
    List<Worker> workers = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      workers.add(pool.borrowWorker(key));
    }
    for (Worker worker : workers) {
      pool.returnWorker(key, worker);
    }

    pool.evictExtraWorkers(/* availableMemoryMb= */ 0);

    verifyNoInteractions(collector);
  }

  @Test
  public void testAutoSize_newKeysDoNotEvictWhileUnmeasured() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    for (Worker worker : pool.borrowTen()) {
      pool.pool.returnWorker(pool.key, worker);
    }

    for (int i = 0; i < 10; i++) {
      WorkerKey newKey = createWorkerKey(fileSystem, "new" + i, /* multiplex= */ false);
      Worker worker = pool.pool.borrowWorker(newKey);
      pool.registerWorker(worker, newKey);
      pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 1000000);
      // Reservations can exceed the memory if one action is allowed despite that.
      pool.pool.evictExtraWorkers(/* availableMemoryMb= */ -1);
      assertThat(pool.pool.getIdleWorkers()).hasSize(10);
      pool.setMemory(worker, newKey, /* memoryMb= */ 100);
    }

    // Once all are measured, there is a reason to evict: only 15 of the 20 workers fit.
    pool.pool.evictExtraWorkers(/* availableMemoryMb= */ 1500);
    assertThat(pool.pool.getIdleWorkers()).hasSize(5);
  }

  @Test
  public void testAutoSize_unmeasuredMemory_staysAtFour() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    pool.measuresMemory = false;

    int peak = pool.run(/* requests= */ 470, /* startMillis= */ 5, /* requestMillis= */ 50);

    assertThat(peak).isEqualTo(4);
  }

  /**
   * {@code ResourceManager} holds its lock while it borrows a worker, and needs the same lock to
   * return one, so borrowing must not wait for a worker to be returned.
   */
  @Test
  public void testAutoSize_idleWorkerEvictedBeforeBorrow_doesNotBlock() throws Exception {
    AutoSizedPool pool = new AutoSizedPool();
    List<Worker> workers = pool.borrowFive();
    // Four active workers and an idle one.
    pool.pool.returnWorker(pool.key, workers.get(4));
    assertThat(pool.hasQuota()).isTrue();
    assertThat(pool.pool.evictWorkers(ImmutableSet.of(workers.get(4).getWorkerId()))).hasSize(1);
    assertThat(pool.hasQuota()).isFalse();

    TestThread thread =
        new TestThread(() -> assertThat(pool.pool.borrowWorker(pool.key)).isNotNull());
    thread.start();
    thread.joinAndAssertState(10000);
  }

  /**
   * There is no timer that looks at blocked requests again, so a request may only be refused while
   * a worker is active whose return or invalidation makes the caller ask again.
   */
  @Test
  public void testAutoSize_onlyRefusesWhileWorkerIsActive() throws Exception {
    for (int seed = 0; seed < 50; seed++) {
      Random random = new Random(seed);
      AutoSizedPool pool = new AutoSizedPool();
      List<Worker> active = new ArrayList<>();
      int requests = 100;
      while (requests > 0) {
        while (requests > 0 && pool.hasQuota()) {
          requests--;
          if (random.nextInt(10) == 0) {
            doThrow(new IOException("failed")).when(factoryMock).create(any());
          }
          try {
            Worker worker = pool.pool.borrowWorker(pool.key);
            if (random.nextInt(4) != 0) {
              pool.setMemory(worker, random.nextInt(200));
            }
            active.add(worker);
          } catch (IOException e) {
            assertThat(e).hasMessageThat().isEqualTo("failed");
          }
          answerCreate();
        }
        if (requests == 0) {
          break;
        }
        assertWithMessage("seed %s", seed).that(active).isNotEmpty();
        pool.clock.advanceMillis(random.nextInt(1000));
        Worker worker = active.remove(random.nextInt(active.size()));
        switch (random.nextInt(8)) {
          case 0 -> worker.getStatus().maybeUpdateStatus(Status.KILLED_UNKNOWN);
          case 1 ->
              worker.getStatus().maybeUpdateStatus(Status.PENDING_KILL_DUE_TO_MEMORY_PRESSURE);
          default -> {}
        }
        if (random.nextInt(8) == 0) {
          pool.pool.invalidateWorker(worker);
        } else {
          pool.pool.returnWorker(pool.key, worker);
        }
        pool.pool.evictExtraWorkers(random.nextInt(1000));
        if (random.nextBoolean()) {
          pool.pool.destroyEvictedWorkers();
        }
        if (random.nextInt(8) == 0) {
          var unused = pool.pool.evictWorkers(pool.pool.getIdleWorkers());
        }
      }
    }
  }

  @Test
  public void testMultiplexDefault_isFixed() throws Exception {
    WorkerKey key = createWorkerKey(fileSystem, "other", /* multiplex= */ true);

    for (int i = 0; i < 8; i++) {
      assertThat(workerPool.hasAvailableQuota(key, /* availableMemoryMb= */ 0)).isTrue();
      var unused = workerPool.borrowWorker(key);
    }

    assertThat(workerPool.hasAvailableQuota(key, /* availableMemoryMb= */ 0)).isFalse();
  }

  /** A pool with a fake clock that is used like the {@code ResourceManager} does. */
  private final class AutoSizedPool {
    private record Running(Worker worker, long finishMillis) {}

    final ManualClock clock = new ManualClock();
    final long startMillis = clock.currentTimeMillis();
    final WorkerKey key = createWorkerKey(fileSystem, "auto", /* multiplex= */ false);
    final WorkerProcessMetricsCollector metricsCollector =
        new WorkerProcessMetricsCollector(
            mock(PsInfoCollector.class), mock(CgroupsInfoCollector.class));
    final WorkerPool pool;
    boolean measuresMemory = true;

    @SafeVarargs
    AutoSizedPool(Map.Entry<String, Integer>... maxInstances) {
      pool =
          new WorkerPoolImpl(
              factoryMock,
              new WorkerPoolConfig(ImmutableList.copyOf(maxInstances), ImmutableList.of()),
              clock,
              metricsCollector);
    }

    void registerWorker(Worker worker, WorkerKey key) {
      metricsCollector.registerWorker(
          worker.getWorkerId(),
          /* processId= */ worker.getWorkerId(),
          worker.getStatus(),
          key.getMnemonic(),
          /* isMultiplex= */ false,
          /* isSandboxed= */ false,
          key.hashCode(),
          /* cgroup= */ null);
    }

    void setMemory(Worker worker, int memoryMb) {
      setMemory(worker, key, memoryMb);
    }

    void setMemory(Worker worker, WorkerKey key, int memoryMb) {
      registerWorker(worker, key);
      metricsCollector
          .getPidToWorkerProcessMetrics()
          .get((long) worker.getWorkerId())
          .addCollectedMetrics(memoryMb * 1024, clock.now());
    }

    boolean hasQuota() {
      return pool.hasAvailableQuota(key, /* availableMemoryMb= */ 1000);
    }

    /** Borrows workers while the pool has quota, up to the given number. */
    List<Worker> borrowAll(int limit) throws Exception {
      List<Worker> workers = new ArrayList<>();
      while (workers.size() < limit && hasQuota()) {
        Worker worker = pool.borrowWorker(key);
        if (measuresMemory) {
          setMemory(worker, /* memoryMb= */ 1);
        }
        workers.add(worker);
      }
      return workers;
    }

    /** Lets requests wait until the pool has five active workers, and returns them. */
    List<Worker> borrowFive() throws Exception {
      List<Worker> workers = borrowAll(4);
      assertThat(hasQuota()).isFalse();
      clock.advanceMillis(3000);
      pool.returnWorker(key, workers.remove(0));
      workers.addAll(borrowAll(2));
      assertThat(workers).hasSize(5);
      assertThat(hasQuota()).isFalse();
      return workers;
    }

    /** Lets requests wait until the pool has ten active workers of 100 MB, and returns them. */
    List<Worker> borrowTen() throws Exception {
      List<Worker> workers = borrowFive();
      while (workers.size() < 10) {
        clock.advanceMillis(3000);
        workers.addAll(borrowAll(1));
      }
      measuresMemory = false;
      for (Worker worker : workers) {
        setMemory(worker, /* memoryMb= */ 100);
      }
      return workers;
    }

    /**
     * Runs requests that are all waiting from the beginning, and returns the largest number that
     * ran at the same time. The first request of a worker takes {@code startMillis} longer.
     */
    int run(int requests, long startMillis, long requestMillis) throws Exception {
      Set<Worker> started = new HashSet<>();
      PriorityQueue<Running> running =
          new PriorityQueue<>(Comparator.comparingLong(Running::finishMillis));
      int peak = 0;
      while (requests > 0 || !running.isEmpty()) {
        for (Worker worker : borrowAll(requests)) {
          requests--;
          long duration = requestMillis + (started.add(worker) ? startMillis : 0);
          running.add(new Running(worker, clock.currentTimeMillis() + duration));
        }
        peak = Math.max(peak, running.size());
        Running next = running.remove();
        clock.advanceMillis(next.finishMillis() - clock.currentTimeMillis());
        pool.returnWorker(key, next.worker());
      }
      return peak;
    }
  }
}
