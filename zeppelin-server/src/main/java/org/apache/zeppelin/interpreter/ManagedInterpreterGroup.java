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
import org.apache.zeppelin.interpreter.lifecycle.IdleInterpreterReclaimer;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.scheduler.Job;
import org.apache.zeppelin.scheduler.Scheduler;
import org.apache.zeppelin.scheduler.SchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * ManagedInterpreterGroup runs under zeppelin server
 */
public class ManagedInterpreterGroup extends InterpreterGroup {

  private static final Logger LOGGER = LoggerFactory.getLogger(ManagedInterpreterGroup.class);

  private enum ProcessState {
    EMPTY,
    STARTING,
    ACTIVE,
    RETIREMENT_PENDING
  }

  private InterpreterSetting interpreterSetting;
  private volatile RemoteInterpreterProcess remoteInterpreterProcess;
  private Object interpreterProcessCreationLock = new Object();
  private final ZeppelinConfiguration zConf;
  private volatile long lastUsedTimeInMillis = System.currentTimeMillis();
  private volatile boolean launchingInterpreterProcess;
  private ProcessState processState = ProcessState.EMPTY;
  private boolean closing;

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
      try {
        if (remoteInterpreterProcess != null
            && processState == ProcessState.RETIREMENT_PENDING) {
          if (remoteInterpreterProcess.isProviderRetirementPending()) {
            try {
              // A fresh user attempt supplies a fresh bounded reconciliation budget while keeping
              // the original admitted provider identity. Never return the failed cached process.
              remoteInterpreterProcess.stop();
            } catch (RuntimeException e) {
              LOGGER.warn("Interpreter provider retirement retry remains pending", e);
            }
          }
          if (remoteInterpreterProcess.isProviderRetirementPending()) {
            throw new IOException("Previous interpreter launch retirement remains pending");
          }
          if (interpreterSetting.getInterpreterGroup(id) != this) {
            // The authoritative terminal listener already persisted the tombstone and removed
            // this exact group. Do not launch a replacement through a stale group object retained
            // by the caller; a fresh attempt must resolve the current registry entry.
            remoteInterpreterProcess = null;
            processState = ProcessState.EMPTY;
            throw new IOException("Retired interpreter group must be resolved again");
          }
          // A later authoritative provider notification may complete retirement. Persist that
          // terminal snapshot before allowing the next launch attempt; never return the dead
          // failed candidate from the process cache.
          interpreterSetting.getRecoveryStorage()
              .onInterpreterClientStop(remoteInterpreterProcess);
          remoteInterpreterProcess = null;
          processState = ProcessState.EMPTY;
        }
        if (remoteInterpreterProcess == null) {
          synchronized (this) {
            if (closing) {
              throw new IOException("Interpreter group is closing");
            }
          }
          interpreterSetting.requireCurrentInterpreterGroup(this);
          launchingInterpreterProcess = true;
          processState = ProcessState.STARTING;
          LOGGER.info("Create InterpreterProcess for InterpreterGroup: {}", getId());
          RemoteInterpreterEventServer eventServer = interpreterSetting.getInterpreterSettingManager()
              .getInterpreterEventServer();
          try {
            synchronized (this) {
              if (closing) {
                throw new IOException("Interpreter group is closing");
              }
              remoteInterpreterProcess = interpreterSetting.createInterpreterProcess(
                  this, userName, properties);
            }
            boolean startCompleted = false;
            try {
              remoteInterpreterProcess.start(userName);
              startCompleted = true;
              remoteInterpreterProcess.init(zConf, id,
                  IdleInterpreterReclaimer.processConfigurationOverrides(zConf,
                      interpreterSetting));
              getInterpreterSetting().getRecoveryStorage()
                      .onInterpreterClientStart(remoteInterpreterProcess);
              processState = ProcessState.ACTIVE;
            } catch (IOException | RuntimeException e) {
              if (startCompleted && remoteInterpreterProcess.isProviderRetirementPending()) {
                try {
                  // A post-admission init/checkpoint failure owns this bounded cleanup attempt.
                  // Later user or close attempts may retry the same admitted provider identity.
                  // A start() failure is first handled by the provider's launch state machine.
                  remoteInterpreterProcess.stop();
                } catch (RuntimeException retirementFailure) {
                  e.addSuppressed(retirementFailure);
                }
              }
              throw e;
            }
          } catch (IOException | RuntimeException e) {
            String callbackToken = eventServer.getCallbackToken(id);
            eventServer.revokeCallbackToken(id, callbackToken);
            if (remoteInterpreterProcess != null) {
              if (!remoteInterpreterProcess.isProviderRetirementPending()) {
                remoteInterpreterProcess = null;
                processState = ProcessState.EMPTY;
              } else {
                processState = ProcessState.RETIREMENT_PENDING;
              }
            } else {
              processState = ProcessState.EMPTY;
            }
            throw e;
          }
        }
        return remoteInterpreterProcess;
      } finally {
        onInterpreterUse();
        launchingInterpreterProcess = false;
      }
    }
  }

  /**
   * A launch takes a while - minutes for Spark on YARN - and counts as activity rather than as
   * idle time.
   *
   * @return whether a process is currently being launched for this group
   */
  public boolean isLaunchingInterpreterProcess() {
    return launchingInterpreterProcess;
  }

  /**
   * Records that this group has just been used, so that server side idle reclaim does not consider
   * it idle. A single volatile write on purpose: while a paragraph runs this is called on every
   * status poll of that paragraph.
   *
   * @see org.apache.zeppelin.interpreter.lifecycle.IdleInterpreterReclaimer
   */
  public void onInterpreterUse() {
    lastUsedTimeInMillis = System.currentTimeMillis();
  }

  public long getLastUsedTimeInMillis() {
    return lastUsedTimeInMillis;
  }

  public RemoteInterpreterProcess getInterpreterProcess() {
    return remoteInterpreterProcess;
  }

  public RemoteInterpreterProcess getRemoteInterpreterProcess() {
    return remoteInterpreterProcess;
  }

  void markRetirementPending(RemoteInterpreterProcess process) {
    synchronized (interpreterProcessCreationLock) {
      synchronized (this) {
        if (remoteInterpreterProcess == process) {
          processState = ProcessState.RETIREMENT_PENDING;
        }
      }
    }
  }


  /**
   * Close all interpreter instances in this group
   */
  @Override
  public void close() {
    LOGGER.info("Close InterpreterGroup: {}", id);
    Map<String, List<Interpreter>> sessionsToClose = new LinkedHashMap<>();
    synchronized (this) {
      closing = true;
      for (Map.Entry<String, List<Interpreter>> entry : sessions.entrySet()) {
        if (sessions.remove(entry.getKey(), entry.getValue())) {
          sessionsToClose.put(entry.getKey(), entry.getValue());
        }
      }
    }

    InterpreterSettingManager manager = interpreterSetting == null
        ? null : interpreterSetting.getInterpreterSettingManager();
    RemoteInterpreterEventServer eventServer =
        manager == null ? null : manager.getInterpreterEventServer();
    for (Map.Entry<String, List<Interpreter>> entry : sessionsToClose.entrySet()) {
      if (eventServer != null) {
        eventServer.revokeExecutionsForSession(this, entry.getKey(), entry.getValue());
      }
      close(entry.getValue());
    }
    closeProcessIfUnused();
  }

  /**
   * Close all interpreter instances in this session
   * @param sessionId
   */
  public void close(String sessionId) {
    LOGGER.info("Close Session: {} for interpreter setting: {}",
        sessionId, interpreterSetting.getName());

    List<Interpreter> interpreters;
    synchronized (this) {
      interpreters = sessions.remove(sessionId);
    }
    InterpreterSettingManager manager = interpreterSetting.getInterpreterSettingManager();
    RemoteInterpreterEventServer eventServer =
        manager == null ? null : manager.getInterpreterEventServer();
    if (eventServer != null) {
      eventServer.revokeExecutionsForSession(this, sessionId, interpreters);
    }
    close(interpreters);

    closeProcessIfUnused();
  }

  private void closeProcessIfUnused() {
    synchronized (interpreterProcessCreationLock) {
      synchronized (this) {
        if (!sessions.isEmpty() || interpreterSetting == null) {
          return;
        }
        RemoteInterpreterProcess process = remoteInterpreterProcess;
        if (process == null) {
          interpreterSetting.removeInterpreterGroup(id, this);
          return;
        }
        LOGGER.info("Retire RemoteInterpreterProcess before removing group {}", id);
        RemoteInterpreterEventServer eventServer = interpreterSetting
            .getInterpreterSettingManager().getInterpreterEventServer();
        String callbackToken = eventServer.getCallbackToken(id);
        if (process.isProviderRetirementPending()) {
          try {
            process.stop();
          } catch (RuntimeException e) {
            LOGGER.warn("Interpreter provider retirement remains pending for group {}", id, e);
          } finally {
            eventServer.revokeCallbackToken(id, callbackToken);
          }
        } else {
          eventServer.revokeCallbackToken(id, callbackToken);
        }
        if (process.isProviderRetirementPending()) {
          LOGGER.warn("Preserve interpreter group {} until exact provider terminal proof", id);
          processState = ProcessState.RETIREMENT_PENDING;
          return;
        }
        try {
          // Persist the terminal snapshot before the group disappears from snapshot traversal.
          interpreterSetting.getRecoveryStorage().onInterpreterClientStop(process);
        } catch (IOException | RuntimeException e) {
          LOGGER.error("Preserve interpreter group after durable tombstone failure", e);
          return;
        }
        remoteInterpreterProcess = null;
        processState = ProcessState.EMPTY;
        interpreterSetting.removeInterpreterGroup(id, this);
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
    if (closing) {
      throw new IllegalStateException("Interpreter group is closing");
    }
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
