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

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
  void blockingProviderCallCannotOutliveAbsoluteDeadline() {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);

    IOException failure = assertThrows(IOException.class, () ->
        ProviderOperationDeadline.call(deadline, "blocked provider operation", () -> {
          Thread.sleep(TimeUnit.SECONDS.toMillis(30));
          return "unexpected";
        }));

    assertTrue(failure.getMessage().contains("provider deadline"));
  }

  @Test
  void providerResultIsReturnedBeforeDeadline() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);

    assertEquals("ok", ProviderOperationDeadline.call(
        deadline, "provider operation", () -> "ok"));
  }
}
