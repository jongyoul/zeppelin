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

package org.apache.zeppelin.flink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.flink.api.common.JobID;
import org.apache.flink.core.execution.JobClient;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class JobManagerTest {

  @Test
  void testRichDuration() {
    String richDuration = JobManager.toRichTimeDuration(18);
    assertEquals("18 seconds", richDuration);

    richDuration = JobManager.toRichTimeDuration(120);
    assertEquals("2 minutes 0 seconds", richDuration);

    richDuration = JobManager.toRichTimeDuration(60 * 60 + 1);
    assertEquals("1 hours 0 minutes 1 seconds", richDuration);

    richDuration = JobManager.toRichTimeDuration(60 * 60 + 60 + 1);
    assertEquals("1 hours 1 minutes 1 seconds", richDuration);

    richDuration = JobManager.toRichTimeDuration(24 * 60 * 60 + 60 + 1);
    assertEquals("1 days 0 hours 1 minutes 1 seconds", richDuration);
  }

  @Test
  void progressPollerExplicitlyBindsAndReleasesAsyncCallbackLease() throws Exception {
    Properties properties = new Properties();
    properties.setProperty("zeppelin.flink.job.check_interval", "60000");
    JobManager manager = new JobManager("http://127.0.0.1:1", "", properties);
    CountDownLatch released = new CountDownLatch(1);
    AtomicBoolean releasedFromExactContext = new AtomicBoolean();
    AtomicReference<InterpreterContext> exactContext = new AtomicReference<>();
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId("note")
        .setParagraphId("paragraph")
        .build();
    exactContext.set(context);
    context.setAsyncCallbackLeaseSupplier(() -> () -> {
      releasedFromExactContext.set(InterpreterContext.get() == exactContext.get());
      released.countDown();
    });
    JobClient jobClient = mock(JobClient.class);
    when(jobClient.getJobID()).thenReturn(new JobID());

    manager.addJob(context, jobClient);
    manager.removeJob("paragraph");

    assertTrue(released.await(5, TimeUnit.SECONDS));
    assertTrue(releasedFromExactContext.get());
  }

  @Test
  void failedAsyncLeaseAcquisitionRollsBackParagraphJobMapping() throws Exception {
    Properties properties = new Properties();
    properties.setProperty("zeppelin.flink.job.check_interval", "60000");
    JobManager manager = new JobManager("http://127.0.0.1:1", "", properties);
    AtomicInteger attempts = new AtomicInteger();
    CountDownLatch released = new CountDownLatch(1);
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId("note")
        .setParagraphId("paragraph")
        .build();
    context.setAsyncCallbackLeaseSupplier(() -> {
      if (attempts.getAndIncrement() == 0) {
        throw new IllegalStateException("simulated lost retain response");
      }
      return released::countDown;
    });
    JobClient jobClient = mock(JobClient.class);
    when(jobClient.getJobID()).thenReturn(new JobID());

    assertThrows(IllegalStateException.class, () -> manager.addJob(context, jobClient));
    manager.addJob(context, jobClient);
    manager.removeJob("paragraph");

    assertTrue(released.await(5, TimeUnit.SECONDS));
    assertEquals(2, attempts.get());
  }

  @Test
  void invalidPollingIntervalDoesNotReserveParagraphJobMapping() throws Exception {
    Properties properties = new Properties();
    properties.setProperty("zeppelin.flink.job.check_interval", "-1");
    JobManager manager = new JobManager("http://127.0.0.1:1", "", properties);
    CountDownLatch released = new CountDownLatch(1);
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId("note")
        .setParagraphId("paragraph")
        .build();
    context.setAsyncCallbackLeaseSupplier(() -> released::countDown);
    JobClient jobClient = mock(JobClient.class);
    when(jobClient.getJobID()).thenReturn(new JobID());

    manager.addJob(context, jobClient);
    properties.setProperty("zeppelin.flink.job.check_interval", "60000");
    manager.addJob(context, jobClient);
    manager.removeJob("paragraph");

    assertTrue(released.await(5, TimeUnit.SECONDS));
  }
}
