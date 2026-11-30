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

/**
 * Two-phase launch. The provider process is held before registration and user-code dispatch until
 * the caller durably stores {@link #getIdentity()} and invokes {@link #release()}.
 */
public interface InterpreterProcessLaunchReservation extends AutoCloseable {
  InterpreterClient getInterpreterClient();

  InterpreterProcessLaunchIdentity getIdentity();

  /** Monotonic deadline shared by preparation, durable admission, release, and launch cleanup. */
  long getAbsoluteDeadlineNanos();

  /** Earlier boundary that preserves time for retirement before the absolute deadline. */
  default long getAdmissionDeadlineNanos() {
    return getAbsoluteDeadlineNanos();
  }

  /** Re-attests the exact provider identity while the process is still held behind its gate. */
  default boolean isIdentityCurrent() {
    return false;
  }

  void release() throws IOException;

  /** Aborts the reservation using the same absolute deadline established before launch. */
  void abort() throws IOException;

  @Override
  default void close() throws IOException {
    abort();
  }
}
