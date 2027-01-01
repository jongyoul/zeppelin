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

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess.TerminalTerminationResult;
import org.apache.zeppelin.scheduler.Job;
import org.apache.zeppelin.scheduler.Scheduler;
import org.apache.zeppelin.scheduler.SchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * ManagedInterpreterGroup runs under zeppelin server
 */
public class ManagedInterpreterGroup extends InterpreterGroup {

  private static final Logger LOGGER = LoggerFactory.getLogger(ManagedInterpreterGroup.class);

  private InterpreterSetting interpreterSetting;
  private volatile RemoteInterpreterProcess remoteInterpreterProcess;
  private Object interpreterProcessCreationLock = new Object();
  private final ZeppelinConfiguration zConf;
  private volatile boolean terminalTerminationInProgress;
  private static final long TERMINAL_STOP_TIMEOUT_MILLIS = 10_000;

  /**
   * Create InterpreterGroup with given id and interpreterSetting, used in ZeppelinServer
   * @param id
   * @param interpreterSetting
   */
  ManagedInterpreterGroup(String id, InterpreterSetting interpreterSetting,
      ZeppelinConfiguration zConf) {
    super(id);
    this.zConf = zConf;
    this.interpreterSetting = interpreterSetting;
  }

  public InterpreterSetting getInterpreterSetting() {
    return interpreterSetting;
  }

  public RemoteInterpreterProcess getOrCreateInterpreterProcess(String userName,
                                                                Properties properties)
      throws IOException {
    synchronized (interpreterProcessCreationLock) {
      if (remoteInterpreterProcess == null) {
        LOGGER.info("Create InterpreterProcess for InterpreterGroup: {}", getId());
        try {
          remoteInterpreterProcess = interpreterSetting.createInterpreterProcess(id, userName,
                  properties);
          remoteInterpreterProcess.start(userName);
          remoteInterpreterProcess.init(zConf);
          if (!interpreterSetting.hasTerminalInterpreter()) {
            getInterpreterSetting().getRecoveryStorage()
                    .onInterpreterClientStart(remoteInterpreterProcess);
          }
        } catch (IOException | RuntimeException e) {
          if (remoteInterpreterProcess != null) {
            if (interpreterSetting.hasTerminalInterpreter()) {
              if (terminateTerminalProcess(remoteInterpreterProcess)) {
                remoteInterpreterProcess = null;
              } else {
                LOGGER.error(
                    "Retaining terminal process attachment because shutdown was not proven");
              }
            } else {
              remoteInterpreterProcess.stop();
              remoteInterpreterProcess = null;
            }
          }
          if (e instanceof IOException) {
            throw (IOException) e;
          }
          throw new IOException("Unable to persist safe interpreter recovery state", e);
        }
      }
      return remoteInterpreterProcess;
    }
  }

  public RemoteInterpreterProcess getInterpreterProcess() {
    return remoteInterpreterProcess;
  }

  public RemoteInterpreterProcess getRemoteInterpreterProcess() {
    return remoteInterpreterProcess;
  }

  public boolean isTerminalTerminationInProgress() {
    return terminalTerminationInProgress;
  }

  public boolean registerInterpreterProcess(int port, String host, String proof)
      throws IOException {
    RemoteInterpreterProcess expected = remoteInterpreterProcess;
    if (expected == null) {
      return false;
    }
    return expected.registerProcess(port, host, proof, process -> {
      if (remoteInterpreterProcess != expected) {
        throw new IOException("Interpreter process attachment changed during registration");
      }
      if (interpreterSetting.hasTerminalInterpreter()) {
        interpreterSetting.getRecoveryStorage().onTerminalProcessRegistered(process);
      }
      if (remoteInterpreterProcess != expected) {
        throw new IOException("Interpreter process attachment changed during registration");
      }
    });
  }

  public boolean stopInterpreterProcess(RemoteInterpreterProcess expectedProcess) {
    synchronized (interpreterProcessCreationLock) {
      if (expectedProcess == null) {
        return true;
      }
      boolean attached = remoteInterpreterProcess == expectedProcess;
      if (interpreterSetting.hasTerminalInterpreter()) {
        if (!terminateTerminalProcess(expectedProcess)) {
          return false;
        }
        if (attached) {
          remoteInterpreterProcess = null;
        }
        return true;
      }
      expectedProcess.stop();
      if (expectedProcess.isRunning()) {
        return false;
      }
      if (!attached) {
        return true;
      }
      try {
        interpreterSetting.getRecoveryStorage().onInterpreterClientStop(expectedProcess);
      } catch (IOException e) {
        LOGGER.error("Fail to store recovery data", e);
      }
      remoteInterpreterProcess = null;
      return true;
    }
  }

  /** Persists the capability of only the currently attached process for crash recovery. */
  public boolean persistTerminalProtocolCapability(RemoteInterpreterProcess expectedProcess) {
    synchronized (interpreterProcessCreationLock) {
      if (expectedProcess == null || remoteInterpreterProcess != expectedProcess) {
        return false;
      }
      try {
        interpreterSetting.getRecoveryStorage().onTerminalProtocolCapability(expectedProcess);
        return true;
      } catch (IOException e) {
        LOGGER.error("Unable to persist terminal protocol capability", e);
        return false;
      }
    }
  }

  private boolean terminateTerminalProcess(RemoteInterpreterProcess process) {
    TerminalTerminationResult result;
    terminalTerminationInProgress = true;
    try {
      result = process.terminateTerminalProcess(
          false,
          () -> interpreterSetting.getRecoveryStorage()
              .onTerminalShutdownAcknowledged(process),
          TERMINAL_STOP_TIMEOUT_MILLIS);
    } finally {
      terminalTerminationInProgress = false;
    }
    if (!result.isConfirmed()) {
      LOGGER.error(
          "Terminal shutdown was not proven for interpreter group {}: "
              + "shutdownAck={}, listenerClosed={}, journaled={}, providerDead={}, endpointDead={}",
          id, result.isShutdownAcknowledged(), result.isListenerClosed(),
          result.isShutdownJournaled(), result.isProviderTerminated(),
          result.isEndpointTerminated());
      return false;
    }
    try {
      interpreterSetting.getRecoveryStorage().onTerminalProcessStopped(process);
      return true;
    } catch (IOException e) {
      LOGGER.error("Unable to durably tombstone terminated terminal process", e);
      return false;
    }
  }


  /**
   * Close all interpreter instances in this group
   */
  @Override
  public void close() {
    LOGGER.info("Close InterpreterGroup: {}", id);
    for (String sessionId : sessions.keySet()) {
      close(sessionId);
    }
  }

  /**
   * Close all interpreter instances in this session
   * @param sessionId
   */
  public void close(String sessionId) {
    LOGGER.info("Close Session: {} for interpreter setting: {}", sessionId, interpreterSetting.getName());
    close(sessions.remove(sessionId));
    //TODO(zjffdu) whether close InterpreterGroup if there's no session left in Zeppelin Server
    RemoteInterpreterProcess processToStop = remoteInterpreterProcess;
    if (sessions.isEmpty() && processToStop != null
        && !stopInterpreterProcess(processToStop)) {
      LOGGER.error(
          "Keeping InterpreterGroup {} because process shutdown was not proven", id);
      return;
    }
    synchronized (this) {
      if (sessions.isEmpty() && interpreterSetting != null
          && remoteInterpreterProcess == null) {
        LOGGER.info("Remove this InterpreterGroup: {} as all the sessions are closed", id);
        interpreterSetting.removeInterpreterGroup(id);
      }
    }
  }

  private void close(Collection<Interpreter> interpreters) {
    if (interpreters == null) {
      return;
    }
    List<Thread> closeThreads = interpreters.stream()
            .map(interpreter -> new Thread(() ->
                    closeInterpreter(interpreter),
                    interpreter.getClass().getSimpleName() + "-close"))
            .peek(t -> t.setUncaughtExceptionHandler((th, e) ->
                    LOGGER.error("Interpreter close error", e)))
            .peek(Thread::start)
            .collect(Collectors.toList());

    for (Thread t : closeThreads) {
      try {
        t.join();
      } catch (InterruptedException e) {
        LOGGER.error("Can't wait interpreter close threads", e);
        Thread.currentThread().interrupt();
        break;
      }
    }
  }

  private void closeInterpreter(Interpreter interpreter) {
    Scheduler scheduler = interpreter.getScheduler();
    try {
      if (Boolean.parseBoolean(
              interpreter.getProperty("zeppelin.interpreter.close.cancel_job", "true"))) {
        for (final Job<?> job : scheduler.getAllJobs()) {
          if (!job.isTerminated()) {
            job.abort();
            job.setStatus(Job.Status.ABORT);
            LOGGER.info("Job {} aborted ", job.getJobName());
          }
        }
      } else {
        LOGGER.info("Keep job running while closing interpreter: {}", interpreter.getClassName());
      }

      LOGGER.info("Trying to close interpreter {}", interpreter.getClassName());
      interpreter.close();
    } catch (InterpreterException e) {
      LOGGER.warn("Fail to close interpreter {}", interpreter.getClassName(), e);
    } finally {
      //TODO(zjffdu) move the close of schedule to Interpreter
      SchedulerFactory.singleton().removeScheduler(scheduler.getName());
    }
  }

  public synchronized List<Interpreter> getOrCreateSession(String user, String sessionId) {
    if (sessions.containsKey(sessionId)) {
      return sessions.get(sessionId);
    } else {
      List<Interpreter> interpreters = interpreterSetting.createInterpreters(user, id, sessionId);
      for (Interpreter interpreter : interpreters) {
        interpreter.setInterpreterGroup(this);
      }
      LOGGER.info("Create Session: {} in InterpreterGroup: {} for user: {}", sessionId, id, user);
      sessions.put(sessionId, interpreters);
      return interpreters;
    }
  }

  @Override
  public boolean isEmpty() {
    return this.sessions.isEmpty();
  }
}
