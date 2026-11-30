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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class InterpreterContextTest {

  @Test
  void testThreadLocal() {
    InterpreterContext.remove();
    assertNull(InterpreterContext.get());

    InterpreterContext.set(InterpreterContext.builder()
        .build());
    assertNotNull(InterpreterContext.get());

    InterpreterContext.remove();
    assertNull(InterpreterContext.get());
  }

  @Test
  void sharedInterpreterDoesNotExposeAnotherThreadsContext() throws Exception {
    CountDownLatch installed = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread victim = new Thread(() -> {
      InterpreterContext.set(InterpreterContext.builder()
          .setNoteId("victim-note")
          .build());
      installed.countDown();
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        InterpreterContext.remove();
      }
    });
    victim.start();
    assertTrue(installed.await(10, TimeUnit.SECONDS));
    try {
      assertTrue(InterpreterContext.getAllContexts().isEmpty());
    } finally {
      release.countDown();
      victim.join(TimeUnit.SECONDS.toMillis(10));
    }
  }

}
