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
package org.apache.zeppelin.interpreter;

import org.apache.zeppelin.interpreter.remote.AppendOutputRunner;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcessListener;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

public class RemoteInterpreterEventServerTest {

  @Test
  void normalizesBracketedIpv6AndRejectsMalformedEndpointHosts() {
    assertEquals("2001:db8::1",
        RemoteInterpreterEventServer.normalizeEndpointHost("[2001:db8::1]"));
    assertEquals("2001:db8::1",
        RemoteInterpreterEventServer.normalizeEndpointHost("2001:db8::1"));
    assertNull(RemoteInterpreterEventServer.normalizeEndpointHost("[]"));
    assertNull(RemoteInterpreterEventServer.normalizeEndpointHost("[hostname]"));
    assertNull(RemoteInterpreterEventServer.normalizeEndpointHost("[2001:db8::1"));
    assertNull(RemoteInterpreterEventServer.normalizeEndpointHost("host\nforged"));
  }

  @Test
  void appendAndReplacementShareOneOrderedExecutionQueue() {
    RemoteInterpreterProcessListener listener = mock(RemoteInterpreterProcessListener.class);
    AppendOutputRunner runner = new AppendOutputRunner(listener, executionId -> true);

    runner.appendBuffer("execution", "note", "para", 0, "owner", "first");
    runner.updateBuffer("execution", "note", "para", 0, "owner",
        InterpreterResult.Type.HTML, "replacement");
    runner.appendBuffer("execution", "note", "para", 0, "owner", "last");
    runner.run();

    InOrder order = inOrder(listener);
    order.verify(listener).onParagraphOutputAppend(
        "note", "para", 0, "owner", "first");
    order.verify(listener).onParagraphOutputUpdated(
        "note", "para", 0, "owner", InterpreterResult.Type.HTML, "replacement");
    order.verify(listener).onParagraphOutputAppend(
        "note", "para", 0, "owner", "last");
  }

  @Test
  void revocationBetweenEnqueueAndDrainDropsTheQueuedCallback() {
    RemoteInterpreterProcessListener listener = mock(RemoteInterpreterProcessListener.class);
    AtomicBoolean active = new AtomicBoolean(true);
    AppendOutputRunner runner = new AppendOutputRunner(
        listener, executionId -> active.get());

    runner.appendBuffer("execution", "note", "para", 0, "owner", "stale");
    active.set(false);
    runner.run();

    verify(listener, never()).onParagraphOutputAppend(
        "note", "para", 0, "owner", "stale");
  }

  @Test
  void queueRejectsAnUnboundedSingleExecution() {
    RemoteInterpreterProcessListener listener = mock(RemoteInterpreterProcessListener.class);
    AppendOutputRunner runner = new AppendOutputRunner(listener, executionId -> true);
    String large = "x".repeat(8 * 1024 * 1024 + 1);

    assertThrows(IllegalStateException.class, () -> runner.appendBuffer(
        "execution", "note", "para", 0, "owner", large));
  }

  @Test
  void concurrentDrainsCannotOvertakeAnInFlightCallback() throws Exception {
    RemoteInterpreterProcessListener listener = mock(RemoteInterpreterProcessListener.class);
    AppendOutputRunner runner = new AppendOutputRunner(listener, executionId -> true);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(invocation -> {
      entered.countDown();
      assertTrue(release.await(5, TimeUnit.SECONDS));
      return null;
    }).when(listener).onParagraphOutputAppend("note", "para", 0, "owner", "first");

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      runner.appendBuffer("execution", "note", "para", 0, "owner", "first");
      Future<?> first = executor.submit(runner);
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      runner.appendBuffer("execution", "note", "para", 0, "owner", "second");
      Future<?> second = executor.submit(runner);
      assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
      release.countDown();
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);

      InOrder order = inOrder(listener);
      order.verify(listener).onParagraphOutputAppend(
          "note", "para", 0, "owner", "first");
      order.verify(listener).onParagraphOutputAppend(
          "note", "para", 0, "owner", "second");
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }
}
