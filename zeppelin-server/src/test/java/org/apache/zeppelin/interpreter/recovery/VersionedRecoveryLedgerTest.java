/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.zeppelin.interpreter.recovery;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionedRecoveryLedgerTest {

  @Test
  void committedAndAtomicTempFilenameGrammarsAreDistinct() {
    String committed = "c3Bhcms.recovery.00000000000000000001."
        + "11111111-1111-1111-1111-111111111111.data";

    assertTrue(VersionedRecoveryLedger.isCommittedEntryName(committed));
    assertEquals(committed,
        VersionedRecoveryLedger.atomicTempDestinationName(committed + "123456.tmp")
            .orElseThrow());
    assertTrue(VersionedRecoveryLedger.atomicTempDestinationName(
        "attacker.recovery.tmp").isEmpty());
    assertTrue(VersionedRecoveryLedger.atomicTempDestinationName(
        committed + ".tmp").isEmpty());
    assertFalse(VersionedRecoveryLedger.isCommittedEntryName(committed + "123456.tmp"));
  }

  @Test
  void markerWriteCrashLeavesTheSyncedProviderRecordRecoverable() throws Exception {
    HostileStore store = new HostileStore();
    VersionedRecoveryLedger ledger = new VersionedRecoveryLedger(store);
    store.failCommitMarker = true;

    assertThrows(IOException.class, () -> ledger.commit("spark", "active-provider"));

    List<VersionedRecoveryLedger.Snapshot> snapshots = ledger.latest();
    assertEquals(1, snapshots.size());
    assertEquals("spark", snapshots.get(0).getSettingName());
    assertEquals("active-provider", snapshots.get(0).getContent());
  }

  @Test
  void renameFalseBackendCannotEraseTheLatestRecordBecauseRenameIsNeverUsed()
      throws Exception {
    HostileStore store = new HostileStore();
    store.renameResult = false;
    VersionedRecoveryLedger ledger = new VersionedRecoveryLedger(store);

    ledger.commit("spark", "active-provider");

    assertEquals("active-provider", ledger.latest().get(0).getContent());
    assertEquals(0, store.renameCalls);
  }

  @Test
  void newGenerationIsDurableBeforeOlderObjectsAreDeleted() throws Exception {
    HostileStore store = new HostileStore();
    VersionedRecoveryLedger ledger = new VersionedRecoveryLedger(store);
    ledger.commit("spark", "active-provider");
    store.operations.clear();

    ledger.commit("spark", "{\"version\":7,\"records\":[]}");

    int lastWrite = -1;
    int firstDelete = Integer.MAX_VALUE;
    for (int index = 0; index < store.operations.size(); index++) {
      if (store.operations.get(index).startsWith("write:")) {
        lastWrite = index;
      } else if (store.operations.get(index).startsWith("delete:")) {
        firstDelete = Math.min(firstDelete, index);
      }
    }
    assertFalse(firstDelete == Integer.MAX_VALUE);
    assertFalse(lastWrite < 0);
    assertFalse(firstDelete < lastWrite);
    assertEquals("{\"version\":7,\"records\":[]}",
        ledger.latest().get(0).getContent());
  }

  @Test
  void crossJvmSameGenerationWritersFailClosedEvenWhenTheirContentMatches()
      throws Exception {
    HostileStore store = new HostileStore();
    store.synchronizeFirstTwoLists = true;
    VersionedRecoveryLedger first = new VersionedRecoveryLedger(
        store, "11111111-1111-1111-1111-111111111111");
    VersionedRecoveryLedger second = new VersionedRecoveryLedger(
        store, "22222222-2222-2222-2222-222222222222");
    ExecutorService writers = Executors.newFixedThreadPool(2);
    try {
      Future<Long> firstCommit = writers.submit(() -> first.commit("spark", "same-provider"));
      Future<Long> secondCommit = writers.submit(() -> second.commit("spark", "same-provider"));
      assertTrue(store.firstTwoLists.await(1, TimeUnit.SECONDS));
      store.releaseFirstTwoLists.countDown();

      int failures = 0;
      for (Future<Long> commit : List.of(firstCommit, secondCommit)) {
        try {
          commit.get(5, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
          assertTrue(e.getCause() instanceof IOException);
          failures++;
        }
      }

      assertTrue(failures >= 1);
      assertThrows(IOException.class, first::latest);
    } finally {
      store.releaseFirstTwoLists.countDown();
      writers.shutdownNow();
    }
  }

  private static final class HostileStore implements VersionedRecoveryLedger.Store {
    private final Map<String, String> objects = new ConcurrentHashMap<>();
    private final List<String> operations = Collections.synchronizedList(new ArrayList<>());
    private boolean failCommitMarker;
    private boolean renameResult;
    private int renameCalls;
    private boolean synchronizeFirstTwoLists;
    private final AtomicInteger listCalls = new AtomicInteger();
    private final CountDownLatch firstTwoLists = new CountDownLatch(2);
    private final CountDownLatch releaseFirstTwoLists = new CountDownLatch(1);

    @Override
    public List<String> list() throws IOException {
      if (synchronizeFirstTwoLists && listCalls.getAndIncrement() < 2) {
        firstTwoLists.countDown();
        try {
          if (!releaseFirstTwoLists.await(5, TimeUnit.SECONDS)) {
            throw new IOException("timed out synchronizing concurrent writers");
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted synchronizing concurrent writers", e);
        }
      }
      return new ArrayList<>(objects.keySet());
    }

    @Override
    public void writeExclusive(String name, String content) throws IOException {
      operations.add("write:" + name);
      if (failCommitMarker && name.endsWith(".commit")) {
        throw new IOException("simulated crash before commit marker");
      }
      if (objects.putIfAbsent(name, content) != null) {
        throw new IOException("exclusive create failed");
      }
    }

    @Override
    public String read(String name) throws IOException {
      String content = objects.get(name);
      if (content == null) {
        throw new IOException("missing object");
      }
      return content;
    }

    @Override
    public void delete(String name) {
      operations.add("delete:" + name);
      objects.remove(name);
    }

    @SuppressWarnings("unused")
    boolean rename(String source, String destination) {
      renameCalls++;
      return renameResult;
    }
  }
}
