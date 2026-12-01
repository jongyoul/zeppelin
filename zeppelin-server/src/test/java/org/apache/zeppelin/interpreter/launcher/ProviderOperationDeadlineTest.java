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
package org.apache.zeppelin.interpreter.launcher;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderOperationDeadlineTest {

  @Test
  void passesRemainingBudgetToProviderConfiguration() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);

    int remainingMillis = ProviderOperationDeadline.remainingMillis(deadline);

    assertTrue(remainingMillis > 0);
    assertTrue(remainingMillis <= 1_000);
  }

  @Test
  void timeoutReturnsPendingHandleWithoutCancellingLateProviderMutation() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25);
    CountDownLatch operationStarted = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    long callStarted = System.nanoTime();

    ProviderOperationDeadline.PendingOperationException pending = assertThrows(
        ProviderOperationDeadline.PendingOperationException.class, () ->
        ProviderOperationDeadline.call(deadline, "late provider operation", () -> {
          operationStarted.countDown();
          release.await();
          return "late";
        }));

    assertTrue(operationStarted.await(1, TimeUnit.SECONDS));
    assertTrue(System.nanoTime() - callStarted < TimeUnit.SECONDS.toNanos(1));
    assertTrue(pending.getMessage().contains("remains pending"));
    assertFalse(pending.isComplete());

    release.countDown();
    long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
    while (!pending.isComplete() && System.nanoTime() < completionDeadline) {
      Thread.yield();
    }
    assertTrue(pending.isComplete());
    assertEquals("late", pending.completedResult());
  }

  @Test
  void providerResultIsReturnedBeforeDeadline() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);

    assertEquals("ok", ProviderOperationDeadline.call(
        deadline, "provider operation", () -> "ok"));
  }

  @Test
  void exhaustedProviderPoolRejectsBeforeTheRejectedOperationCanMutate() throws Exception {
    CountDownLatch started = new CountDownLatch(
        ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS);
    CountDownLatch release = new CountDownLatch(1);
    List<ProviderOperationDeadline.PendingOperationException> pending = new ArrayList<>();
    try {
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS;
           index++) {
        pending.add(assertThrows(ProviderOperationDeadline.PendingOperationException.class, () ->
            ProviderOperationDeadline.call(
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
                "pool occupant", () -> {
                  started.countDown();
                  release.await();
                  return null;
                })));
      }
      assertTrue(started.await(1, TimeUnit.SECONDS));
      AtomicBoolean rejectedOperationRan = new AtomicBoolean();

      ProviderOperationDeadline.CapacityExhaustedException exhausted = assertThrows(
          ProviderOperationDeadline.CapacityExhaustedException.class, () ->
          ProviderOperationDeadline.call(
              System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
              "rejected provider operation", () -> {
                rejectedOperationRan.set(true);
                return null;
              }));

      assertTrue(exhausted.getMessage().contains("before submission"));
      assertFalse(rejectedOperationRan.get());
      assertEquals("retired", ProviderOperationDeadline.callCleanup(
          System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
          "exact provider cleanup", () -> "retired"));
    } finally {
      release.countDown();
      long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (ProviderOperationDeadline.PendingOperationException operation : pending) {
        while (!operation.isComplete() && System.nanoTime() < completionDeadline) {
          Thread.yield();
        }
        assertTrue(operation.isComplete());
        operation.completedResult();
      }
    }
  }

  @Test
  void exhaustedCleanupPoolRejectsBeforeTheRejectedOperationCanMutate() throws Exception {
    CountDownLatch started = new CountDownLatch(
        ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS);
    CountDownLatch release = new CountDownLatch(1);
    List<ProviderOperationDeadline.PendingOperationException> pending = new ArrayList<>();
    try {
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS;
           index++) {
        pending.add(assertThrows(ProviderOperationDeadline.PendingOperationException.class, () ->
            ProviderOperationDeadline.callCleanup(
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
                "cleanup pool occupant", () -> {
                  started.countDown();
                  release.await();
                  return null;
                })));
      }
      assertTrue(started.await(1, TimeUnit.SECONDS));
      AtomicBoolean rejectedOperationRan = new AtomicBoolean();

      ProviderOperationDeadline.CapacityExhaustedException exhausted = assertThrows(
          ProviderOperationDeadline.CapacityExhaustedException.class, () ->
              ProviderOperationDeadline.callCleanup(
                  System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
                  "rejected cleanup operation", () -> {
                    rejectedOperationRan.set(true);
                    return null;
                  }));

      assertTrue(exhausted.getMessage().contains("before submission"));
      assertFalse(rejectedOperationRan.get());
      assertEquals("admitted", ProviderOperationDeadline.call(
          System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
          "independent admission operation", () -> "admitted"));
    } finally {
      release.countDown();
      long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (ProviderOperationDeadline.PendingOperationException operation : pending) {
        while (!operation.isComplete() && System.nanoTime() < completionDeadline) {
          Thread.yield();
        }
        assertTrue(operation.isComplete());
        operation.completedResult();
      }
    }
  }
}
