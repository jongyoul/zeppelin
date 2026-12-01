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

package org.apache.zeppelin.interpreter.remote;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.thrift.TException;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.server.ServerContext;
import org.apache.thrift.server.TServerEventHandler;
import org.apache.thrift.transport.TSaslServerTransport;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.display.AngularObjectRegistry;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.display.GUI;
import org.apache.zeppelin.interpreter.Constants;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.InterpreterGroup;
import org.apache.zeppelin.interpreter.InterpreterHookListener;
import org.apache.zeppelin.interpreter.InterpreterHookRegistry;
import org.apache.zeppelin.interpreter.InterpreterHookRegistry.HookType;
import org.apache.zeppelin.interpreter.InterpreterOutput;
import org.apache.zeppelin.interpreter.InterpreterOutputListener;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.interpreter.InterpreterResult.Code;
import org.apache.zeppelin.interpreter.InterpreterResultMessage;
import org.apache.zeppelin.interpreter.InterpreterResultMessageOutput;
import org.apache.zeppelin.interpreter.LazyOpenInterpreter;
import org.apache.zeppelin.interpreter.LifecycleManager;
import org.apache.zeppelin.interpreter.thrift.InterpreterCompletion;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterContext;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResult;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService;
import org.apache.zeppelin.resource.DistributedResourcePool;
import org.apache.zeppelin.resource.ExecutionScopedResourcePool;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceResponseErrors;
import org.apache.zeppelin.resource.ResourceResponseLimits;
import org.apache.zeppelin.resource.ResourceResponseMethodInvoker;
import org.apache.zeppelin.resource.ResourceResponseSerializer;
import org.apache.zeppelin.resource.ResourcePool;
import org.apache.zeppelin.resource.ResourceSet;
import org.apache.zeppelin.scheduler.ExecutorFactory;
import org.apache.zeppelin.scheduler.Job;
import org.apache.zeppelin.scheduler.Job.Status;
import org.apache.zeppelin.scheduler.JobListener;
import org.apache.zeppelin.scheduler.Scheduler;
import org.apache.zeppelin.scheduler.SchedulerFactory;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.sasl.SaslException;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Entry point for Interpreter process.
 * Accepting thrift connections from ZeppelinServer.
 */
public class RemoteInterpreterServer extends Thread
    implements RemoteInterpreterService.Iface {

  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterServer.class);
  private static final String TEST_CALLBACK_CREDENTIAL =
      "remote-interpreter-server-test-callback-credential";
  private static final String TEST_COMMAND_CREDENTIAL =
      "remote-interpreter-server-test-command-credential";
  private static final long CALLBACK_REGISTRATION_TIMEOUT_SECONDS = 30;
  private static final long ASYNC_CALLBACK_RENEW_SECONDS = 60;
  private static final String DISTRIBUTED_CREDENTIAL_FILE = "zeppelin-interpreter-credential";

  public static final int DEFAULT_SHUTDOWN_TIMEOUT = 2000;

  private String interpreterGroupId;
  private InterpreterGroup interpreterGroup;
  private AngularObjectRegistry angularObjectRegistry;
  private InterpreterHookRegistry hookRegistry;
  private DistributedResourcePool resourcePool;
  private final AngularObjectRegistryListener executionAngularListener =
      new AngularObjectRegistryListener() {
        private RemoteInterpreterEventClient currentClient() {
          InterpreterContext context = InterpreterContext.get();
          if (context == null || context.getIntpEventClient() == null) {
            throw new IllegalStateException("Angular callback has no live execution");
          }
          return context.getIntpEventClient();
        }

        @Override
        public void onAddAngularObject(String groupId, AngularObject angularObject) {
          currentClient().onAddAngularObject(groupId, angularObject);
        }

        @Override
        public void onUpdateAngularObject(String groupId, AngularObject angularObject) {
          currentClient().onUpdateAngularObject(groupId, angularObject);
        }

        @Override
        public void onRemoveAngularObject(String groupId, AngularObject angularObject) {
          currentClient().onRemoveAngularObject(groupId, angularObject);
        }
      };
  private Gson gson = new Gson();
  private String launcherEnv = System.getenv("ZEPPELIN_INTERPRETER_LAUNCHER");

  private String intpEventServerHost;
  private int intpEventServerPort;
  private volatile String intpEventCallbackToken;
  private final String commandToken;
  private final boolean callbackRegistrationRequired;
  private final CountDownLatch callbackRegistrationReady;
  private final CountDownLatch callbackRegistrationComplete;
  private String host;
  private int port;
  private TThreadPoolServer server;
  private ExecutorService commandExecutor;
  private final Object intpEventClientLock = new Object();
  RemoteInterpreterEventClient intpEventClient;
  private volatile RemoteInterpreterEventClient executionCallbackFacade;
  private final ConcurrentMap<InterpreterContext, ExecutionCallbackBinding>
      executionCallbackClients = new ConcurrentHashMap<>();
  private LifecycleManager lifecycleManager;

  // Hold information for manual progress update
  private ConcurrentMap<String, Integer> progressMap = new ConcurrentHashMap<>();

  // keep track of the running jobs for job recovery.
  private ConcurrentMap<String, InterpretJob> runningJobs = new ConcurrentHashMap<>();
  // cache result threshold, result cache is for purpose of recover paragraph even after
  // paragraph is finished
  private int resultCacheInSeconds;
  private ScheduledExecutorService resultCleanService = Executors.newSingleThreadScheduledExecutor();

  private boolean isTest;
  // Whether calling System.exit to force shutdown interpreter process.
  // In Flink K8s application mode, RemoteInterpreterServer#main is called via reflection by flink framework.
  // We should not call System.exit in this scenario when RemoteInterpreterServer is stopped,
  // Otherwise flink will think flink job is exited abnormally and will try to restart this
  // pod (RemoteInterpreterServer)
  private boolean isForceShutdown = true;

  private Properties zProperties;

  private static Thread shutdownThread;

  public RemoteInterpreterServer(String intpEventServerHost,
                                 int intpEventServerPort,
                                 String interpreterGroupId,
                                 String portRange) throws Exception {
    this(intpEventServerHost, intpEventServerPort, portRange, interpreterGroupId, false);
  }

  public RemoteInterpreterServer(String intpEventServerHost,
                                 int intpEventServerPort,
                                 String portRange,
                                 String interpreterGroupId,
                                 boolean isTest) throws Exception {
    this(intpEventServerHost, intpEventServerPort, portRange, interpreterGroupId, isTest,
        constructorBootstrapCredentials(intpEventServerHost, isTest),
        intpEventServerHost != null && !isTest);
  }

  private RemoteInterpreterServer(String intpEventServerHost,
                                  int intpEventServerPort,
                                  String portRange,
                                  String interpreterGroupId,
                                  boolean isTest,
                                  BootstrapCredentials credentials,
                                  boolean callbackRegistrationRequired) throws Exception {
    this(intpEventServerHost, intpEventServerPort, portRange, interpreterGroupId, isTest,
        credentials.callbackToken, credentials.commandToken, callbackRegistrationRequired);
  }

  private static BootstrapCredentials constructorBootstrapCredentials(
      String intpEventServerHost, boolean isTest) throws IOException {
    if (intpEventServerHost == null) {
      return new BootstrapCredentials(null, null);
    }
    if (isTest) {
      return new BootstrapCredentials(TEST_CALLBACK_CREDENTIAL, TEST_COMMAND_CREDENTIAL);
    }
    return loadBootstrapCredentials();
  }

  RemoteInterpreterServer(String intpEventServerHost,
                          int intpEventServerPort,
                          String portRange,
                          String interpreterGroupId,
                          boolean isTest,
                          String callbackCredential) throws Exception {
    this(intpEventServerHost, intpEventServerPort, portRange, interpreterGroupId, isTest,
        callbackCredential, intpEventServerHost != null && !isTest);
  }

  RemoteInterpreterServer(String intpEventServerHost,
                          int intpEventServerPort,
                          String portRange,
                          String interpreterGroupId,
                          boolean isTest,
                          String callbackCredential,
                          boolean callbackRegistrationRequired) throws Exception {
    this(intpEventServerHost, intpEventServerPort, portRange, interpreterGroupId, isTest,
        callbackCredential,
        isTest ? TEST_COMMAND_CREDENTIAL : null,
        callbackRegistrationRequired);
  }

  RemoteInterpreterServer(String intpEventServerHost,
                          int intpEventServerPort,
                          String portRange,
                          String interpreterGroupId,
                          boolean isTest,
                          String callbackCredential,
                          String commandCredential,
                          boolean callbackRegistrationRequired) throws Exception {
    super("RemoteInterpreterServer-Thread");
    if (intpEventServerHost == null) {
      throw new IllegalArgumentException(
          "Standalone DevInterpreter mode requires an authenticated server endpoint");
    }
    if (intpEventServerHost != null && StringUtils.isBlank(callbackCredential)) {
      throw new IllegalArgumentException(
          "Interpreter callback credential is required before startup");
    }
    if (null != intpEventServerHost) {
      this.intpEventServerHost = intpEventServerHost;
      this.intpEventServerPort = intpEventServerPort;
      this.port = RemoteInterpreterUtils.findAvailablePort(portRange);
      this.host = RemoteInterpreterUtils.findAvailableHostAddress();
    } else {
      // DevInterpreter
      this.port = intpEventServerPort;
    }
    this.isTest = isTest;
    this.interpreterGroupId = interpreterGroupId;
    this.intpEventCallbackToken = callbackCredential;
    this.commandToken = commandCredential;
    if (intpEventServerHost != null && StringUtils.isBlank(commandToken)) {
      throw new IllegalArgumentException(
          "Interpreter command credential is required before startup");
    }
    this.callbackRegistrationRequired = callbackRegistrationRequired;
    this.callbackRegistrationReady = new CountDownLatch(
        interpreterGroupId != null
            && interpreterGroupId.endsWith("-" + Constants.EXISTING_PROCESS) ? 1 : 0);
    this.callbackRegistrationComplete = new CountDownLatch(
        callbackRegistrationRequired ? 1 : 0);
  }

  @Override
  public void run() {
    RemoteInterpreterService.Processor<RemoteInterpreterServer> processor =
      new RemoteInterpreterService.Processor<>(this);
    try (TServerSocket tSocket = new TServerSocket(
        port, InterpreterRpcSasl.SASL_SOCKET_TIMEOUT_MILLIS)) {
      TSaslServerTransport.Factory commandTransportFactory =
          InterpreterRpcSasl.serverTransportFactory(interpreterGroupId, commandToken);
      commandExecutor = new ThreadPoolExecutor(
          2, 64, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128),
          new ThreadPoolExecutor.CallerRunsPolicy());
      server = new TThreadPoolServer(
      new TThreadPoolServer.Args(tSocket)
        .stopTimeoutVal(DEFAULT_SHUTDOWN_TIMEOUT)
        .stopTimeoutUnit(TimeUnit.MILLISECONDS)
        .transportFactory(commandTransportFactory)
        .protocolFactory(new TBinaryProtocol.Factory(
            true, true, ResourceResponseLimits.MAX_MESSAGE_BYTES,
            ResourceResponseLimits.MAX_CONTAINER_ELEMENTS))
        .minWorkerThreads(2)
        .maxWorkerThreads(64)
        .requestTimeout(30)
        .requestTimeoutUnit(TimeUnit.SECONDS)
        .executorService(commandExecutor)
        .processor(processor));
      server.setServerEventHandler(new ConfidentialCommandTransportVerifier());

      if (callbackRegistrationRequired) {
        Thread registerThread = new Thread(new RegisterRunnable());
        registerThread.setName("RegisterThread");
        registerThread.start();
      }
      LOGGER.info("Launching ThriftServer at {}:{}", this.host, this.port);
      server.serve();
    } catch (TTransportException | SaslException e) {
      LOGGER.error("Failure in TTransport", e);
    } finally {
      if (commandExecutor != null) {
        commandExecutor.shutdownNow();
      }
    }
    LOGGER.info("RemoteInterpreterServer-Thread finished");
  }

  private static final class ConfidentialCommandTransportVerifier
      implements TServerEventHandler {
    @Override
    public void preServe() {
    }

    @Override
    public ServerContext createContext(TProtocol input, TProtocol output) {
      TTransport transport = input.getTransport();
      if (!(transport instanceof TSaslServerTransport)) {
        throw new SecurityException("Interpreter command connection is not authenticated");
      }
      try {
        InterpreterRpcSasl.requireConfidentiality((TSaslServerTransport) transport);
      } catch (SaslException e) {
        throw new SecurityException(
            "Interpreter command connection is not confidential", e);
      }
      return null;
    }

    @Override
    public void deleteContext(ServerContext serverContext, TProtocol input, TProtocol output) {
    }

    @Override
    public void processContext(ServerContext serverContext,
                               TTransport input,
                               TTransport output) {
    }
  }

  @Override
  public void init(Map<String, String> properties) throws InterpreterRPCException, TException {
    this.zProperties = new Properties();
    this.zProperties.putAll(properties);
    if (intpEventServerHost != null && !isTest
        && !InterpreterRpcSasl.PROTOCOL_VERSION.equals(
            zProperties.getProperty(InterpreterRpcSasl.PROTOCOL_VERSION_PROPERTY))) {
      throw new InterpreterRPCException(
          "Interpreter security protocol negotiation failed; coordinated restart required");
    }
    this.zProperties.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY);
    String configuredGroupId = zProperties.getProperty(
        RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY);
    if (configuredGroupId != null && !configuredGroupId.equals(interpreterGroupId)) {
      throw new InterpreterRPCException("Interpreter callback group id does not match");
    }
    try {
      lifecycleManager = createLifecycleManager();
      lifecycleManager.onInterpreterProcessStarted(interpreterGroupId);
    } catch (Exception e) {
      throw new InterpreterRPCException("Fail to create LifecycleManager, cause: " + e.toString());
    }

    if (intpEventServerHost != null && (!isTest || callbackRegistrationRequired)) {
      if (StringUtils.isBlank(intpEventCallbackToken)) {
        throw new InterpreterRPCException("Interpreter callback credential is required");
      }
      int connectionPoolSize = Integer.parseInt(
              zProperties.getProperty("zeppelin.interpreter.connection.poolsize", "100"));
      LOGGER.info("Creating RemoteInterpreterEventClient with connection pool size: {}",
              connectionPoolSize);
      synchronized (intpEventClientLock) {
        // reconnect() has already installed and propagated the runtime client when this is a
        // recovered process. Replacing it here would leave existing interpreter contexts with a
        // closed client.
        if (intpEventClient == null) {
          intpEventClient = createInterpreterEventClient(
              intpEventServerHost, intpEventServerPort, connectionPoolSize);
        }
        getExecutionCallbackFacade();
      }
      // An externally managed process can start before Zeppelin has installed its pre-shared
      // credential. init() carries only this readiness signal, never the credential itself.
      callbackRegistrationReady.countDown();
      try {
        if (!callbackRegistrationComplete.await(
            getCallbackRegistrationTimeoutSeconds(), TimeUnit.SECONDS)) {
          throw new InterpreterRPCException(
              "Timed out authenticating the interpreter callback registration");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterpreterRPCException(
            "Interrupted while authenticating the interpreter callback registration");
      }
    }
  }

  @Override
  public void shutdown() throws InterpreterRPCException, TException {
    // unRegisterInterpreterProcess should be a sync operation (outside of shutdown thread),
    // otherwise it would cause data mismatch between zeppelin server & interpreter process.
    // e.g. zeppelin server start a new interpreter process, while previous interpreter process
    // uniregister it with the same interpreter group id: flink-shared-process.
    if (intpEventClient != null) {
      try {
        LOGGER.info("Unregister interpreter process");
        intpEventClient.unRegisterInterpreterProcess();
      } catch (Exception e) {
        LOGGER.error("Fail to unregister remote interpreter process", e);
      }
    }
    if (shutdownThread != null) {
      // no need to call shutdownhook twice
      if (Runtime.getRuntime().removeShutdownHook(shutdownThread)) {
        LOGGER.debug("ShutdownHook removed, because of a regular shutdown");
      } else {
        LOGGER.warn("The ShutdownHook could not be removed");
      }
    }

    Thread shutDownThread = new ShutdownThread(ShutdownThread.CAUSE_SHUTDOWN_CALL);
    shutDownThread.start();
  }

  public Properties getProperties() {
    return this.zProperties;
  }

  public LifecycleManager getLifecycleManager() {
    return this.lifecycleManager;
  }

  public int getPort() {
    return port;
  }

  public boolean isRunning() {
    if (server == null) {
      return false;
    } else {
      return server.isServing();
    }
  }

  private LifecycleManager createLifecycleManager() throws Exception {
    String lifecycleManagerClass = zProperties.getProperty(
            "zeppelin.interpreter.lifecyclemanager.class",
            "org.apache.zeppelin.interpreter.lifecycle.NullLifecycleManager");
    Class<?> clazz = Class.forName(lifecycleManagerClass);
    LOGGER.info("Creating interpreter lifecycle manager: {}", lifecycleManagerClass);
    return (LifecycleManager) clazz.getConstructor(Properties.class, RemoteInterpreterServer.class)
            .newInstance(zProperties, this);
  }

  long getCallbackRegistrationTimeoutSeconds() {
    return CALLBACK_REGISTRATION_TIMEOUT_SECONDS;
  }

  public static void main(String[] args) throws Exception {
    String zeppelinServerHost = null;
    int port = Constants.ZEPPELIN_INTERPRETER_DEFAUlT_PORT;
    String portRange = ":";
    String interpreterGroupId = null;
    if (args.length == 0) {
      throw new IllegalArgumentException(
          "Standalone DevInterpreter mode requires host, port, and interpreter group");
    }
    if (args.length > 0) {
      zeppelinServerHost = args[0];
      port = Integer.parseInt(args[1]);
      interpreterGroupId = args[2];
      if (args.length > 3) {
        portRange = args[3];
      }
    }
    if (args.length > 4) {
      throw new IllegalArgumentException(
          "Interpreter credentials must not be passed in process arguments");
    }
    BootstrapCredentials credentials;
    try {
      awaitLaunchRelease();
      credentials = loadBootstrapCredentials();
    } catch (Exception e) {
      deleteUnconsumedCredentialFile();
      throw e;
    }
    RemoteInterpreterServer remoteInterpreterServer = new RemoteInterpreterServer(
        zeppelinServerHost, port, portRange, interpreterGroupId, false,
        credentials.callbackToken, credentials.commandToken, zeppelinServerHost != null);
    remoteInterpreterServer.start();

    /*
     * Registration of a ShutdownHook in case of an unpredictable system call
     * Examples: STRG+C, SIGTERM via kill
     */
    shutdownThread = remoteInterpreterServer.new ShutdownThread(ShutdownThread.CAUSE_SHUTDOWN_HOOK);
    Runtime.getRuntime().addShutdownHook(shutdownThread);

    remoteInterpreterServer.join();
    LOGGER.info("RemoteInterpreterServer thread is finished");

    /* TODO(pdallig): Remove System.exit(0) if the thrift server can be shut down successfully.
     * https://github.com/apache/thrift/commit/9cb1c794cd39cfb276771f8e52f0306eb8d462fd
     * should be part of the next release and solve the problem.
     * We may have other threads that are not terminated successfully.
     */
    if (remoteInterpreterServer.isForceShutdown) {
      LOGGER.info("Force shutting down");
      System.exit(0);
    }
  }

  private static void awaitLaunchRelease() throws IOException {
    String configuredGate = System.getenv(InterpreterRpcSasl.LAUNCH_GATE_ENV);
    if (StringUtils.isBlank(configuredGate)) {
      return;
    }
    long deadlineEpochMillis;
    try {
      deadlineEpochMillis = Long.parseLong(System.getenv(
          InterpreterRpcSasl.LAUNCH_GATE_DEADLINE_ENV));
    } catch (NumberFormatException e) {
      throw new IOException("Interpreter launch gate deadline is invalid", e);
    } catch (NullPointerException e) {
      throw new IOException("Interpreter launch gate deadline is unavailable", e);
    }
    long timeoutMillis = deadlineEpochMillis - System.currentTimeMillis();
    if (timeoutMillis < 1 || timeoutMillis > TimeUnit.MINUTES.toMillis(10)) {
      throw new IOException("Interpreter launch gate deadline is out of range");
    }
    awaitLaunchRelease(Path.of(configuredGate).toAbsolutePath().normalize(), timeoutMillis);
  }

  static void awaitLaunchRelease(Path gate, long timeoutMillis) throws IOException {
    if (gate == null || timeoutMillis < 1
        || timeoutMillis > TimeUnit.MINUTES.toMillis(10)) {
      throw new IOException("Interpreter launch gate is invalid");
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (!Files.exists(gate, LinkOption.NOFOLLOW_LINKS)) {
      if (System.nanoTime() >= deadline) {
        throw new IOException("Interpreter launch was not durably admitted before deadline");
      }
      try {
        TimeUnit.MILLISECONDS.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted before interpreter launch admission", e);
      }
    }
    if (!Files.isRegularFile(gate, LinkOption.NOFOLLOW_LINKS)
        || Files.size(gate) > 32
        || !"release".equals(Files.readString(gate, StandardCharsets.UTF_8).trim())) {
      throw new IOException("Interpreter launch gate is invalid");
    }
    Files.delete(gate);
  }

  private static void deleteUnconsumedCredentialFile() {
    String configuredPath = System.getenv(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV);
    Path credentialFile = StringUtils.isBlank(configuredPath)
        ? Path.of(DISTRIBUTED_CREDENTIAL_FILE) : Path.of(configuredPath);
    try {
      Files.deleteIfExists(credentialFile);
    } catch (IOException e) {
      LOGGER.warn("Unable to remove unconsumed interpreter credential file", e);
    }
  }

  private static BootstrapCredentials loadBootstrapCredentials() throws IOException {
    return loadBootstrapCredentials(System.getenv(), Path.of(DISTRIBUTED_CREDENTIAL_FILE));
  }

  static BootstrapCredentials loadBootstrapCredentials(
      Map<String, String> environment, Path defaultCredentialFile) throws IOException {
    if (StringUtils.isAnyNotBlank(
        environment.get(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV),
        environment.get(InterpreterRpcSasl.COMMAND_TOKEN_ENV))) {
      throw new IOException("Interpreter credentials must not be inherited through the environment");
    }
    String configuredPath = environment.get(
        InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV);
    Path credentialFile = StringUtils.isBlank(configuredPath)
        ? defaultCredentialFile : Path.of(configuredPath);
    if (!Files.isRegularFile(credentialFile, LinkOption.NOFOLLOW_LINKS)
        || Files.size(credentialFile) > 256) {
      throw new IOException("Interpreter credential file is unavailable or invalid");
    }
    try {
      verifyOwnerOnlyCredentialFile(credentialFile);
      List<String> lines = Files.readAllLines(credentialFile, StandardCharsets.UTF_8);
      if (lines.size() != 2 || !lines.get(0).matches("[A-Za-z0-9_-]{43}")
          || !lines.get(1).matches("[A-Za-z0-9_-]{43}")) {
        throw new IOException("Interpreter credential file contents are invalid");
      }
      return new BootstrapCredentials(lines.get(0), lines.get(1));
    } finally {
      Files.deleteIfExists(credentialFile);
    }
  }

  static void verifyOwnerOnlyCredentialFile(Path credentialFile) throws IOException {
    PosixFileAttributeView posix = Files.getFileAttributeView(
        credentialFile, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (posix != null) {
      Set<PosixFilePermission> permissions = posix.readAttributes().permissions();
      if (permissions.contains(PosixFilePermission.GROUP_READ)
          || permissions.contains(PosixFilePermission.GROUP_WRITE)
          || permissions.contains(PosixFilePermission.GROUP_EXECUTE)
          || permissions.contains(PosixFilePermission.OTHERS_READ)
          || permissions.contains(PosixFilePermission.OTHERS_WRITE)
          || permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
        throw new IOException("Interpreter credential file permissions are not owner-only");
      }
      return;
    }

    AclFileAttributeView acl = Files.getFileAttributeView(
        credentialFile, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (acl == null) {
      throw new IOException("Interpreter credential file permissions cannot be verified");
    }
    UserPrincipal owner = Files.getOwner(credentialFile, LinkOption.NOFOLLOW_LINKS);
    boolean ownerCanRead = false;
    for (AclEntry entry : acl.getAcl()) {
      if (entry.type() != AclEntryType.ALLOW) {
        continue;
      }
      if (!owner.equals(entry.principal())) {
        throw new IOException("Interpreter credential file ACL is not owner-only");
      }
      ownerCanRead |= entry.permissions().contains(AclEntryPermission.READ_DATA);
    }
    if (!ownerCanRead) {
      throw new IOException("Interpreter credential file owner cannot read the file");
    }
  }

  static final class BootstrapCredentials {
    final String callbackToken;
    final String commandToken;

    private BootstrapCredentials(String callbackToken, String commandToken) {
      this.callbackToken = callbackToken;
      this.commandToken = commandToken;
    }
  }

  @Override
  public void createInterpreter(String interpreterGroupId, String sessionId, String
      className, Map<String, String> properties, String userName) throws InterpreterRPCException, TException {
    try {
      if (interpreterGroup == null) {
        interpreterGroup = new InterpreterGroup(interpreterGroupId);
        angularObjectRegistry = new AngularObjectRegistry(
            interpreterGroup.getId(), executionAngularListener);
        hookRegistry = new InterpreterHookRegistry();
        resourcePool = new DistributedResourcePool(
            interpreterGroup.getId(), getExecutionCallbackFacade());
        interpreterGroup.setInterpreterHookRegistry(hookRegistry);
        interpreterGroup.setAngularObjectRegistry(angularObjectRegistry);
        interpreterGroup.setResourcePool(resourcePool);

        if (properties.containsKey("zeppelin.interpreter.output.limit")) {
          InterpreterOutput.LIMIT = Integer.parseInt(
                  properties.get("zeppelin.interpreter.output.limit"));
        }

        resultCacheInSeconds =
                Integer.parseInt(properties.getOrDefault("zeppelin.interpreter.result.cache", "0"));
      }

      boolean isPresent = Optional.ofNullable(interpreterGroup.get(sessionId)).orElse(new ArrayList<>()).stream()
              .filter(m -> m.getClassName().equals(className)).findAny().isPresent();
      if (isPresent) {
        LOGGER.info("interpreter {} is existing", className);
        return;
      }

      Class<Interpreter> replClass = (Class<Interpreter>) Object.class.forName(className);
      Properties p = new Properties();
      p.putAll(properties);
      setSystemProperty(p);

      Constructor<Interpreter> constructor =
              replClass.getConstructor(new Class[]{Properties.class});
      Interpreter interpreter = constructor.newInstance(p);
      interpreter.setClassloaderUrls(new URL[]{});

      interpreter.setInterpreterGroup(interpreterGroup);
      interpreter.setUserName(userName);

      interpreterGroup.addInterpreterToSession(new LazyOpenInterpreter(interpreter), sessionId);

      this.isForceShutdown = Boolean.parseBoolean(properties.getOrDefault("zeppelin.interpreter.forceShutdown", "true"));
      LOGGER.info("Instantiate interpreter {}, isForceShutdown: {}", className, isForceShutdown);
    } catch (Exception e) {
      LOGGER.error(e.getMessage(), e);
      throw new InterpreterRPCException("Fail to create interpreter, cause: " + e.toString());
    }
  }

  protected InterpreterGroup getInterpreterGroup() {
    return interpreterGroup;
  }

  protected ResourcePool getResourcePool() {
    return resourcePool;
  }

  protected RemoteInterpreterEventClient getIntpEventClient() {
    return intpEventClient;
  }

  private void setSystemProperty(Properties properties) {
    for (Object key : properties.keySet()) {
      if (!RemoteInterpreterUtils.isEnvString((String) key)) {
        String value = properties.getProperty((String) key);
        if (!StringUtils.isBlank(value)) {
          System.setProperty((String) key, properties.getProperty((String) key));
        }
      }
    }
  }

  protected Interpreter getInterpreter(String sessionId, String className)
          throws InterpreterRPCException, TException {
    if (interpreterGroup == null) {
      throw new InterpreterRPCException("Interpreter instance " + className + " not created");
    }
    synchronized (interpreterGroup) {
      List<Interpreter> interpreters = interpreterGroup.get(sessionId);
      if (interpreters == null) {
        throw new InterpreterRPCException("Interpreter " + className + " not initialized");
      }
      for (Interpreter inp : interpreters) {
        if (inp.getClassName().equals(className)) {
          return inp;
        }
      }
    }
    throw new InterpreterRPCException("Interpreter instance " + className + " not found");
  }

  @Override
  public void open(String sessionId, String className) throws InterpreterRPCException, TException {
    LOGGER.info("Open Interpreter {} for session {}", className, sessionId);
    Interpreter intp = getInterpreter(sessionId, className);
    try {
      intp.open();
    } catch (InterpreterException e) {
      throw new InterpreterRPCException(e.toString());
    }
  }

  @Override
  public void close(String sessionId, String className) throws InterpreterRPCException, TException {
    // close interpreters
    if (interpreterGroup != null) {
      synchronized (interpreterGroup) {
        List<Interpreter> interpreters = interpreterGroup.get(sessionId);
        if (interpreters != null) {
          Iterator<Interpreter> it = interpreters.iterator();
          while (it.hasNext()) {
            Interpreter inp = it.next();
            boolean isOpen = true;
            if (inp instanceof LazyOpenInterpreter) {
              LazyOpenInterpreter lazy = (LazyOpenInterpreter) inp;
              isOpen = lazy.isOpen();
            }
            // only remove the open and matched interpreter
            if (inp.getClassName().equals(className) && isOpen) {
              try {
                LOGGER.debug("Trying to close interpreter {} with scheduler thread{}", inp.getClassName(), inp.getScheduler().getName());
                inp.close();
                // close the thread
                inp.getScheduler().stop();
              } catch (InterpreterException e) {
                LOGGER.warn("Fail to close interpreter", e);
              }
              it.remove();
              break;
            }
          }
        }
      }
    }
  }

  @Override
  public void reconnect(String host, int port) throws InterpreterRPCException, TException {
    throw new InterpreterRPCException(
        "Interpreter recovery requires a coordinated process restart");
  }

  RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                             int eventServerPort,
                                                             int connectionPoolSize) {
    return createInterpreterEventClient(
        eventServerHost, eventServerPort, connectionPoolSize, intpEventCallbackToken);
  }

  RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                             int eventServerPort,
                                                             int connectionPoolSize,
                                                             String callbackToken) {
    return new RemoteInterpreterEventClient(eventServerHost, eventServerPort,
        connectionPoolSize, interpreterGroupId, callbackToken);
  }

  private RemoteInterpreterEventClient currentExecutionCallbackClient() {
    InterpreterContext context = InterpreterContext.get();
    ExecutionCallbackBinding binding =
        context == null ? null : executionCallbackClients.get(context);
    return binding == null ? null : binding.client;
  }

  private RemoteInterpreterEventClient getExecutionCallbackFacade() {
    RemoteInterpreterEventClient facade = executionCallbackFacade;
    if (facade == null) {
      synchronized (intpEventClientLock) {
        facade = executionCallbackFacade;
        if (facade == null) {
          facade = new RemoteInterpreterEventClient(
              interpreterGroupId, this::currentExecutionCallbackClient);
          executionCallbackFacade = facade;
        }
      }
    }
    return facade;
  }

  @Override
  public RemoteInterpreterResult interpret(String sessionId,
                                           String className,
                                           String st,
                                           RemoteInterpreterContext interpreterContext)
          throws InterpreterRPCException, TException {
    RemoteInterpreterEventClient executionClient = null;
    InterpreterContext context = null;
    ExecutionCallbackBinding executionBinding = null;
    try {
      if (LOGGER.isDebugEnabled()) {
        LOGGER.debug("st:\n{}", st);
      }
      lifecycleManager.onInterpreterUse(interpreterGroupId);

      Interpreter intp = getInterpreter(sessionId, className);
      Map<String, String> localProperties = new HashMap<>(
          interpreterContext.getLocalProperties());
      String executionToken = localProperties.remove(
          RemoteInterpreterEventClient.EXECUTION_TOKEN_PROPERTY);
      if (StringUtils.isBlank(executionToken)) {
        throw new InterpreterRPCException("Interpreter execution credential is required");
      }
      RemoteInterpreterContext scopedContext = new RemoteInterpreterContext(interpreterContext);
      scopedContext.setLocalProperties(localProperties);
      executionClient = new RemoteInterpreterEventClient(
          intpEventServerHost, intpEventServerPort,
          Math.min(4, Integer.parseInt(zProperties.getProperty(
              "zeppelin.interpreter.connection.poolsize", "100"))),
          interpreterGroupId, executionToken);
      context = convert(scopedContext, getExecutionCallbackFacade());
      context.setInterpreterClassName(intp.getClassName());
      executionBinding = new ExecutionCallbackBinding(executionClient, context);
      context.setAsyncCallbackLeaseSupplier(executionBinding::retainAsyncCallbacks);
      if (executionCallbackClients.putIfAbsent(context, executionBinding) != null) {
        throw new InterpreterRPCException("Interpreter execution callback is already registered");
      }

      InterpretJob interpretJob = null;
      boolean isRecover = Boolean.parseBoolean(
              context.getLocalProperties().getOrDefault("isRecover", "false"));
      if (isRecover) {
        throw new InterpreterRPCException(
            "Live paragraph recovery is disabled after callback credential rotation");
      } else {
        Scheduler scheduler = intp.getScheduler();
        InterpretJobListener jobListener = new InterpretJobListener();
        interpretJob = new InterpretJob(
                context.getParagraphId(),
                "RemoteInterpretJob_" + System.currentTimeMillis(),
                jobListener,
                intp,
                st,
                context,
                executionBinding::bindCurrentThread,
                executionBinding::clearCurrentThread);
        runningJobs.put(context.getParagraphId(), interpretJob);
        scheduler.submit(interpretJob);
      }

      while (!interpretJob.isTerminated()) {
        JobListener jobListener = interpretJob.getListener();
        synchronized (jobListener) {
          try {
            jobListener.wait(1000);
          } catch (InterruptedException e) {
            LOGGER.info("Exception in RemoteInterpreterServer while interpret, jobListener.wait", e);
          }
        }
      }

      progressMap.remove(context.getParagraphId());
      String completedParagraphId = context.getParagraphId();
      resultCleanService.schedule(() -> {
        runningJobs.remove(completedParagraphId);
      }, resultCacheInSeconds, TimeUnit.SECONDS);

      InterpreterResult result = interpretJob.getReturn();
      // in case of job abort in PENDING status, result can be null
      if (result == null) {
        result = new InterpreterResult(Code.KEEP_PREVIOUS_RESULT);
      }
      return convert(result,
              context.getConfig(),
              context.getGui(),
              context.getNoteGui());
    } catch (Exception e) {
      LOGGER.error("Internal error when interpret code", e);
      throw new InterpreterRPCException(e.toString());
    } finally {
      if (executionBinding != null) {
        executionBinding.finishInterpret();
      } else if (executionClient != null) {
        executionClient.close();
      }
    }
  }

  class RegisterRunnable implements Runnable {

    @Override
    public void run() {
      LOGGER.info("Start registration");
      // wait till the server is serving
      while (!Thread.currentThread().isInterrupted() && server != null && !server.isServing()) {
        try {
          Thread.sleep(1000);
        } catch (InterruptedException e) {
          LOGGER.info("InterruptedException received", e);
          Thread.currentThread().interrupt();
        }
      }
      if (!Thread.currentThread().isInterrupted()) {
        RegisterInfo registerInfo = new RegisterInfo(host, port, interpreterGroupId);
        String bootstrapToken = intpEventCallbackToken;
        String runtimeToken = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
            bootstrapToken, registerInfo);
        boolean tryRuntimeCredential = false;
        try {
          callbackRegistrationReady.await();
          long registrationDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(
              getCallbackRegistrationTimeoutSeconds());
          while (!Thread.currentThread().isInterrupted()
              && server != null && server.isServing()
              && callbackRegistrationComplete.getCount() != 0
              && System.nanoTime() < registrationDeadline) {
            RemoteInterpreterEventClient registrationClient = null;
            try {
              // Registration has its own short-lived transport. The server can call init() as
              // soon as processStarted() is handled, before the registration reply is written;
              // sharing the runtime client would let init() close that in-flight transport.
              registrationClient = createInterpreterEventClient(
                  intpEventServerHost, intpEventServerPort, 1,
                  tryRuntimeCredential ? runtimeToken : bootstrapToken);
              LOGGER.info("Registering interpreter process");
              registrationClient.registerInterpreterProcess(registerInfo);
              if (tryRuntimeCredential) {
                installRuntimeCallbackCredential(runtimeToken);
                callbackRegistrationComplete.countDown();
                LOGGER.info("Registered interpreter process with rotated runtime credential");
              } else {
                // A bootstrap success is not sufficient. The server commits by revoking every
                // bootstrap transport, so the next attempt must prove the derived runtime key.
                tryRuntimeCredential = true;
              }
            } catch (Exception e) {
              LOGGER.warn("Interpreter callback registration failed; retrying: {}", e.getMessage());
              tryRuntimeCredential = !tryRuntimeCredential;
              long remainingMillis = TimeUnit.NANOSECONDS.toMillis(
                  registrationDeadline - System.nanoTime());
              if (remainingMillis > 0) {
                Thread.sleep(Math.min(1000, remainingMillis));
              }
            } finally {
              if (registrationClient != null) {
                registrationClient.close();
              }
            }
          }
          if (!Thread.currentThread().isInterrupted()
              && server != null && server.isServing()
              && callbackRegistrationComplete.getCount() != 0) {
            LOGGER.error("Interpreter callback registration timed out; shutting down");
            shutdown();
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          LOGGER.info("Interrupted while waiting to register the interpreter process");
        } catch (Exception e) {
          LOGGER.error("Failed to shut down after callback registration failure", e);
        }
      }

      if (callbackRegistrationComplete.getCount() == 0
          && launcherEnv != null && "yarn".endsWith(launcherEnv)) {
        try {
          YarnUtils.register(host, port);
          ScheduledExecutorService yarnHeartbeat = ExecutorFactory.singleton()
            .createOrGetScheduled("RM-Heartbeat", 1);
          yarnHeartbeat.scheduleAtFixedRate(YarnUtils::heartbeat, 0, 1, TimeUnit.MINUTES);
        } catch (Exception e) {
          LOGGER.error("Fail to register yarn app", e);
        }
      }
      LOGGER.info("Registration finished");
    }
  }

  private void installRuntimeCallbackCredential(String runtimeToken) {
    synchronized (intpEventClientLock) {
      intpEventCallbackToken = runtimeToken;
      if (intpEventClient != null) {
        intpEventClient.close();
        intpEventClient = null;
      }
      if (zProperties != null) {
        int connectionPoolSize = Integer.parseInt(
            zProperties.getProperty("zeppelin.interpreter.connection.poolsize", "100"));
        intpEventClient = createInterpreterEventClient(
            intpEventServerHost, intpEventServerPort, connectionPoolSize, runtimeToken);
      }
    }
  }

  class ShutdownThread extends Thread {
    private final String cause;

    public static final String CAUSE_SHUTDOWN_HOOK = "ShutdownHook";
    public static final String CAUSE_SHUTDOWN_CALL = "ShutdownCall";

    public ShutdownThread(String cause) {
      super("ShutdownThread");
      this.cause = cause;
    }

    @Override
    public void run() {
      LOGGER.info("Shutting down...");
      LOGGER.info("Shutdown initialized by {}", cause);

      if (interpreterGroup != null) {
        synchronized (interpreterGroup) {
          for (List<Interpreter> session : interpreterGroup.values()) {
            for (Interpreter interpreter : session) {
              try {
                interpreter.close();
              } catch (InterpreterException e) {
                LOGGER.warn("Fail to close interpreter", e);
              }
            }
          }
        }
      }
      if (!isTest) {
        SchedulerFactory.singleton().destroy();
        ExecutorFactory.singleton().shutdownAll();
      }

      if ("yarn".equals(launcherEnv)) {
        try {
          YarnUtils.unregister(true, "");
        } catch (Exception e) {
          LOGGER.error("Fail to unregister yarn app", e);
        }
      }
      for (ExecutionCallbackBinding binding :
          new ArrayList<>(executionCallbackClients.values())) {
        binding.closeLocal();
      }
      resultCleanService.shutdownNow();
      // Try to unregister the interpreter process in case the interpreter process exit unpredictable via ShutdownHook
      if (intpEventClient != null && CAUSE_SHUTDOWN_HOOK.equals(cause)) {
        try {
          LOGGER.info("Unregister interpreter process");
          intpEventClient.unRegisterInterpreterProcess();
        } catch (Exception e) {
          LOGGER.error("Fail to unregister remote interpreter process", e);
        }
      }

      server.stop();

      // server.stop() does not always finish server.serve() loop
      // sometimes server.serve() is hanging even after server.stop() call.
      // this case, need to force kill the process

      long startTime = System.currentTimeMillis();
      while (System.currentTimeMillis() - startTime < (DEFAULT_SHUTDOWN_TIMEOUT + 100) &&
              server.isServing()) {
        try {
          Thread.sleep(300);
        } catch (InterruptedException e) {
          LOGGER.info("Exception in RemoteInterpreterServer while shutdown, Thread.sleep", e);
          Thread.currentThread().interrupt();
        }
      }

      if (server.isServing() && isForceShutdown) {
        LOGGER.info("Force shutting down");
        System.exit(1);
      }

      LOGGER.info("Shutting down");
    }

  }

  class InterpretJobListener implements JobListener {

    @Override
    public void onProgressUpdate(Job<?> job, int progress) {
    }

    @Override
    public void onStatusChange(Job<?> job, Status before, Status after) {
      synchronized (this) {
        notifyAll();
      }
    }
  }

  private final class ExecutionCallbackBinding {
    private final RemoteInterpreterEventClient client;
    private final InterpreterContext context;
    private final String asyncLeaseId = UUID.randomUUID().toString();
    private int asyncRetainers;
    private boolean retentionPublished;
    private boolean retentionAcknowledged;
    private boolean interpretFinished;
    private boolean closed;
    private ScheduledFuture<?> renewalFuture;

    private ExecutionCallbackBinding(RemoteInterpreterEventClient client,
                                     InterpreterContext context) {
      this.client = client;
      this.context = context;
    }

    private InterpreterContext.AsyncCallbackLease retainAsyncCallbacks() {
      synchronized (this) {
        if (closed || interpretFinished) {
          throw new IllegalStateException("Interpreter execution callback is no longer active");
        }
        asyncRetainers++;
        if (!retentionAcknowledged) {
          // Publish the transaction id before the RPC. If the response is lost after the server
          // commits, finishInterpret() still owns an idempotent release for the exact lease.
          retentionPublished = true;
          try {
            client.retainAsyncExecution(
                context.getNoteId(), context.getParagraphId(), asyncLeaseId);
            retentionAcknowledged = true;
            scheduleRenewal();
          } catch (RuntimeException e) {
            asyncRetainers--;
            throw e;
          }
        }
      }
      return new InterpreterContext.AsyncCallbackLease() {
        private boolean released;

        @Override
        public synchronized void close() {
          if (!released) {
            released = true;
            releaseAsyncCallbacks();
          }
        }
      };
    }

    private void releaseAsyncCallbacks() {
      boolean releaseRemote = false;
      synchronized (this) {
        if (closed || asyncRetainers == 0) {
          return;
        }
        asyncRetainers--;
        releaseRemote = interpretFinished && asyncRetainers == 0;
      }
      if (releaseRemote) {
        releaseRemoteAndClose();
      }
    }

    private void finishInterpret() {
      boolean closeNow;
      boolean releaseRemote;
      synchronized (this) {
        interpretFinished = true;
        closeNow = asyncRetainers == 0;
        releaseRemote = closeNow && retentionPublished;
      }
      if (releaseRemote) {
        releaseRemoteAndClose();
      } else if (closeNow) {
        closeLocal();
      }
    }

    private void releaseRemoteAndClose() {
      try {
        cancelRenewal();
        client.releaseAsyncExecution(
            context.getNoteId(), context.getParagraphId(), asyncLeaseId);
      } catch (RuntimeException e) {
        // A lost release response cannot re-authorize the local process. The server also revokes
        // this execution on replacement, session close, credential rotation, or process teardown.
        LOGGER.warn("Unable to release retained interpreter callback execution", e);
      } finally {
        closeLocal();
      }
    }

    private void closeLocal() {
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
        cancelRenewal();
      }
      executionCallbackClients.remove(context, this);
      client.close();
    }

    private void scheduleRenewal() {
      if (renewalFuture == null) {
        renewalFuture = resultCleanService.scheduleWithFixedDelay(() -> {
          synchronized (ExecutionCallbackBinding.this) {
            if (closed || !retentionAcknowledged) {
              return;
            }
            try {
              client.renewAsyncExecution(
                  context.getNoteId(), context.getParagraphId(), asyncLeaseId);
            } catch (RuntimeException e) {
              // The server-side absolute lease expires if renewal cannot be authenticated. Do not
              // create a replacement execution identity from mutable interpreter context.
              LOGGER.warn("Unable to renew retained interpreter callback execution", e);
            }
          }
        }, ASYNC_CALLBACK_RENEW_SECONDS, ASYNC_CALLBACK_RENEW_SECONDS, TimeUnit.SECONDS);
      }
    }

    private synchronized void cancelRenewal() {
      if (renewalFuture != null) {
        renewalFuture.cancel(false);
        renewalFuture = null;
      }
    }

    private void bindCurrentThread() {
      // InterpreterContext.set() in InterpretJob establishes the execution scope. Child threads
      // inherit that context and resolve this exact revocable binding.
    }

    private void clearCurrentThread() {
      // InterpreterContext.remove() clears the job thread; interpret() removes the binding and
      // closes the client after the job reaches terminal state.
    }
  }

  public static class InterpretJob extends Job<InterpreterResult> {

    private Interpreter interpreter;
    private String script;
    private InterpreterContext context;
    private Map<String, Object> infos;
    private InterpreterResult results;
    private final Runnable executionStarted;
    private final Runnable executionFinished;

    public InterpretJob(
        String jobId,
        String jobName,
        JobListener listener,
        Interpreter interpreter,
        String script,
        InterpreterContext context) {
      this(jobId, jobName, listener, interpreter, script, context, () -> { }, () -> { });
    }

    public InterpretJob(
        String jobId,
        String jobName,
        JobListener listener,
        Interpreter interpreter,
        String script,
        InterpreterContext context,
        Runnable executionStarted,
        Runnable executionFinished) {
      super(jobId, jobName, listener);
      this.interpreter = interpreter;
      this.script = script;
      this.context = context;
      this.executionStarted = executionStarted;
      this.executionFinished = executionFinished;
    }

    @Override
    public InterpreterResult getReturn() {
      return results;
    }

    @Override
    public int progress() {
      return 0;
    }

    @Override
    public Map<String, Object> info() {
      if (infos == null) {
        infos = new HashMap<>();
      }
      return infos;
    }

    private void processInterpreterHooks(final String noteId) {
      InterpreterHookListener hookListener = new InterpreterHookListener() {
        @Override
        public void onPreExecute(String script) {
          String cmdDev = interpreter.getHook(noteId, HookType.PRE_EXEC_DEV.getName());
          String cmdUser = interpreter.getHook(noteId, HookType.PRE_EXEC.getName());

          // User defined hook should be executed before dev hook
          List<String> cmds = Arrays.asList(cmdDev, cmdUser);
          for (String cmd : cmds) {
            if (cmd != null) {
              script = cmd + '\n' + script;
            }
          }

          InterpretJob.this.script = script;
        }

        @Override
        public void onPostExecute(String script) {
          String cmdDev = interpreter.getHook(noteId, HookType.POST_EXEC_DEV.getName());
          String cmdUser = interpreter.getHook(noteId, HookType.POST_EXEC.getName());

          // User defined hook should be executed after dev hook
          List<String> cmds = Arrays.asList(cmdUser, cmdDev);
          for (String cmd : cmds) {
            if (cmd != null) {
              script += '\n' + cmd;
            }
          }

          InterpretJob.this.script = script;
        }
      };
      hookListener.onPreExecute(script);
      hookListener.onPostExecute(script);
    }

    @Override
    public InterpreterResult jobRun() throws Throwable {
      ClassLoader currentThreadContextClassloader = Thread.currentThread().getContextClassLoader();
      try {
        executionStarted.run();
        InterpreterContext.set(context);
        // clear the result of last run in frontend before running this paragraph.
        context.out.clear();

        InterpreterResult result = null;

        // Open the interpreter instance prior to calling interpret().
        // This is necessary because the earliest we can register a hook
        // is from within the open() method.
        LazyOpenInterpreter lazy = (LazyOpenInterpreter) interpreter;
        if (!lazy.isOpen()) {
          lazy.open();
          result = lazy.executePrecode(context);
        }

        if (result == null || result.code() == Code.SUCCESS) {
          // Add hooks to script from registry.
          // note scope first, followed by global scope.
          // Here's the code after hooking:
          //     global_pre_hook
          //     note_pre_hook
          //     script
          //     note_post_hook
          //     global_post_hook
          processInterpreterHooks(context.getNoteId());
          processInterpreterHooks(null);
          LOGGER.debug("Script after hooks: {}", script);
          result = interpreter.interpret(script, context);
        }

        // data from context.out is prepended to InterpreterResult if both defined
        context.out.flush();
        List<InterpreterResultMessage> resultMessages = context.out.toInterpreterResultMessage();

        for (InterpreterResultMessage resultMessage : result.message()) {
          // only add non-empty InterpreterResultMessage
          if (!StringUtils.isBlank(resultMessage.getData())) {
            resultMessages.add(resultMessage);
          }
        }

        List<String> stringResult = new ArrayList<>();
        for (InterpreterResultMessage msg : resultMessages) {
          if (msg.getType() == InterpreterResult.Type.IMG) {
            LOGGER.debug("InterpreterResultMessage: IMAGE_DATA");
          } else {
            LOGGER.debug("InterpreterResultMessage: {}", msg);
          }
          stringResult.add(msg.getData());
        }
        // put result into resource pool
        if (context.getLocalProperties().containsKey("saveAs")) {
          if (stringResult.size() == 1) {
            LOGGER.info("Saving result into ResourcePool as single string: " +
                    context.getLocalProperties().get("saveAs"));
            context.getResourcePool().put(
                    context.getLocalProperties().get("saveAs"), stringResult.get(0));
          } else {
            LOGGER.info("Saving result into ResourcePool as string list: " +
                    context.getLocalProperties().get("saveAs"));
            context.getResourcePool().put(
                    context.getLocalProperties().get("saveAs"), stringResult);
          }
        }
        return new InterpreterResult(result.code(), resultMessages);
      } catch (Throwable e) {
        return new InterpreterResult(Code.ERROR, ExceptionUtils.getStackTrace(e));
      } finally {
        Thread.currentThread().setContextClassLoader(currentThreadContextClassloader);
        InterpreterContext.remove();
        executionFinished.run();
      }
    }

    @Override
    protected boolean jobAbort() {
      return false;
    }

    @Override
    public void setResult(InterpreterResult result) {
      this.results = result;
    }
  }


  @Override
  public void cancel(String sessionId,
                     String className,
                     RemoteInterpreterContext interpreterContext)
          throws InterpreterRPCException, TException {
    LOGGER.info("cancel {} {}", className, interpreterContext.getParagraphId());
    Interpreter intp = getInterpreter(sessionId, className);
    String jobId = interpreterContext.getParagraphId();
    Job<?> job = intp.getScheduler().getJob(jobId);

    if (job != null && job.getStatus() == Status.PENDING) {
      job.setStatus(Status.ABORT);
    } else {
      Thread thread = new Thread( ()-> {
        try {
          intp.cancel(convert(interpreterContext, (InterpreterOutput) null));
        } catch (InterpreterException e) {
          LOGGER.error("Fail to cancel paragraph: {}", interpreterContext.getParagraphId());
        }
      });
      thread.start();
    }
  }

  @Override
  public int getProgress(String sessionId, String className,
                         RemoteInterpreterContext interpreterContext)
          throws InterpreterRPCException, TException {
    lifecycleManager.onInterpreterUse(interpreterGroupId);

    Integer manuallyProvidedProgress = progressMap.get(interpreterContext.getParagraphId());
    if (manuallyProvidedProgress != null) {
      return manuallyProvidedProgress;
    } else {
      Interpreter intp = getInterpreter(sessionId, className);
      if (intp == null) {
        throw new InterpreterRPCException("No interpreter " + className + " existed for session " + sessionId);
      }
      try {
        return intp.getProgress(convert(interpreterContext, (InterpreterOutput) null));
      } catch (InterpreterException e) {
        throw new InterpreterRPCException(e.toString());
      }
    }
  }


  @Override
  public String getFormType(String sessionId, String className)
          throws InterpreterRPCException, TException{
    Interpreter intp = getInterpreter(sessionId, className);
    try {
      return intp.getFormType().toString();
    } catch (InterpreterException e) {
      throw new InterpreterRPCException(e.toString());
    }
  }

  @Override
  public List<InterpreterCompletion> completion(String sessionId,
                                                String className,
                                                String buf,
                                                int cursor,
                                                RemoteInterpreterContext remoteInterpreterContext)
          throws InterpreterRPCException, TException{
    Interpreter intp = getInterpreter(sessionId, className);
    try {
      return intp.completion(buf, cursor, convert(remoteInterpreterContext,
          (InterpreterOutput) null));
    } catch (InterpreterException e) {
      throw new InterpreterRPCException("Fail to get completion, cause: " + e.getMessage());
    }
  }

  private InterpreterContext convert(RemoteInterpreterContext ric) {
    return convert(ric, getExecutionCallbackFacade());
  }

  private InterpreterContext convert(RemoteInterpreterContext ric,
                                     RemoteInterpreterEventClient callbackClient) {
    return convert(ric, callbackClient, createInterpreterOutput(
        ric.getNoteId(), ric.getParagraphId(), executionOwnerOf(ric), callbackClient));
  }

  private static String executionOwnerOf(RemoteInterpreterContext ric) {
    AuthenticationInfo authenticationInfo =
        AuthenticationInfo.fromJson(ric.getAuthenticationInfo());
    return authenticationInfo == null ? null : authenticationInfo.getUser();
  }

  private InterpreterContext convert(RemoteInterpreterContext ric, InterpreterOutput output) {
    return convert(ric, getExecutionCallbackFacade(), output);
  }

  private InterpreterContext convert(RemoteInterpreterContext ric,
                                     RemoteInterpreterEventClient callbackClient,
                                     InterpreterOutput output) {
    return InterpreterContext.builder()
        .setNoteId(ric.getNoteId())
        .setNoteName(ric.getNoteName())
        .setParagraphId(ric.getParagraphId())
        .setReplName(ric.getReplName())
        .setParagraphTitle(ric.getParagraphTitle())
        .setParagraphText(ric.getParagraphText())
        .setLocalProperties(ric.getLocalProperties())
        .setAuthenticationInfo(AuthenticationInfo.fromJson(ric.getAuthenticationInfo()))
        .setGUI(GUI.fromJson(ric.getGui()))
        .setConfig(gson.fromJson(ric.getConfig(),
                   new TypeToken<Map<String, Object>>() {}.getType()))
        .setNoteGUI(GUI.fromJson(ric.getNoteGui()))
        .setAngularObjectRegistry(interpreterGroup.getAngularObjectRegistry())
        .setResourcePool(new ExecutionScopedResourcePool(
            interpreterGroup.getResourcePool(), callbackClient))
        .setInterpreterOut(output)
        .setIntpEventClient(callbackClient)
        .setProgressMap(progressMap)
        .build();
  }


  protected InterpreterOutput createInterpreterOutput(final String noteId, final String
      paragraphId, final String executionOwner) {
    return createInterpreterOutput(
        noteId, paragraphId, executionOwner, getExecutionCallbackFacade());
  }

  protected InterpreterOutput createInterpreterOutput(final String noteId, final String
      paragraphId, final String executionOwner,
      final RemoteInterpreterEventClient callbackClient) {
    return new InterpreterOutput(new InterpreterOutputListener() {
      @Override
      public void onUpdateAll(InterpreterOutput out) {
        try {
          callbackClient.onInterpreterOutputUpdateAll(
              noteId, paragraphId, executionOwner, out.toInterpreterResultMessage());
        } catch (IOException e) {
          LOGGER.error(e.getMessage(), e);
        }
      }

      @Override
      public void onAppend(int index, InterpreterResultMessageOutput out, byte[] line) {
        String output = new String(line);
        LOGGER.debug("Output Append: {}", output);
        callbackClient.onInterpreterOutputAppend(
            noteId, paragraphId, index, executionOwner, output);
      }

      @Override
      public void onUpdate(int index, InterpreterResultMessageOutput out) {
        String output;
        try {
          output = new String(out.toByteArray());
          LOGGER.debug("Output Update for index {}: {}", index, output);
          callbackClient.onInterpreterOutputUpdate(
              noteId, paragraphId, index, executionOwner, out.getType(), output);
        } catch (IOException e) {
          LOGGER.error(e.getMessage(), e);
        }
      }
    });
  }

  private RemoteInterpreterResult convert(InterpreterResult result,
                                          Map<String, Object> config, GUI gui, GUI noteGui) {

    List<RemoteInterpreterResultMessage> msg = new LinkedList<>();
    for (InterpreterResultMessage m : result.message()) {
      msg.add(new RemoteInterpreterResultMessage(
          m.getType().name(),
          m.getData()));
    }

    return new RemoteInterpreterResult(
        result.code().name(),
        msg,
        gson.toJson(config),
        gui.toJson(),
        noteGui.toJson());
  }

  @Override
  public String getStatus(String sessionId, String jobId)
          throws InterpreterRPCException, TException{

    lifecycleManager.onInterpreterUse(interpreterGroupId);
    if (interpreterGroup == null) {
      return Status.UNKNOWN.name();
    }

    synchronized (interpreterGroup) {
      List<Interpreter> interpreters = interpreterGroup.get(sessionId);
      if (interpreters == null) {
        return Status.UNKNOWN.name();
      }

      for (Interpreter intp : interpreters) {
        Scheduler scheduler = intp.getScheduler();
        if (scheduler != null) {
          Job<?> job = scheduler.getJob(jobId);
          if (job != null) {
            return job.getStatus().name();
          }
        }
      }
    }
    return Status.UNKNOWN.name();
  }

  /**
   * called when object is updated in client (web) side.
   *
   * @param name
   * @param noteId      noteId where the update issues
   * @param paragraphId paragraphId where the update issues
   * @param object
   * @throws InterpreterRPCException, TException
   */
  @Override
  public void angularObjectUpdate(String name, String noteId, String paragraphId, String object)
          throws InterpreterRPCException, TException{
    AngularObjectRegistry registry = interpreterGroup.getAngularObjectRegistry();
    // first try local objects
    AngularObject ao = registry.get(name, noteId, paragraphId);
    if (ao == null) {
      LOGGER.debug("Angular object {} not exists", name);
      return;
    }

    if (object == null) {
      ao.set(null, false);
      return;
    }

    Object oldObject = ao.get();
    Object value = null;
    if (oldObject != null) {  // first try with previous object's type
      try {
        value = gson.fromJson(object, oldObject.getClass());
        ao.set(value, false);
        return;
      } catch (Exception e) {
        // it's not a previous object's type. proceed to treat as a generic type
        LOGGER.debug(e.getMessage(), e);
      }
    }

    // Generic java object type for json.
    if (value == null) {
      try {
        value = gson.fromJson(object,
            new TypeToken<Map<String, Object>>() {
            }.getType());
      } catch (Exception e) {
        // it's not a generic json object, too. okay, proceed to threat as a string type
        LOGGER.debug(e.getMessage(), e);
      }
    }

    // try string object type at last
    if (value == null) {
      value = gson.fromJson(object, String.class);
    }

    ao.set(value, false);
  }

  /**
   * When zeppelinserver initiate angular object add.
   * Dont't need to emit event to zeppelin server
   */
  @Override
  public void angularObjectAdd(String name, String noteId, String paragraphId, String object)
          throws InterpreterRPCException, TException{
    AngularObjectRegistry registry = interpreterGroup.getAngularObjectRegistry();
    // first try local objects
    AngularObject ao = registry.get(name, noteId, paragraphId);
    if (ao != null) {
      angularObjectUpdate(name, noteId, paragraphId, object);
      return;
    }

    // Generic java object type for json.
    Object value = null;
    try {
      value = gson.fromJson(object,
          new TypeToken<Map<String, Object>>() {
          }.getType());
    } catch (Exception e) {
      // it's okay. proceed to treat object as a string
      LOGGER.debug(e.getMessage(), e);
    }

    // try string object type at last
    if (value == null) {
      value = gson.fromJson(object, String.class);
    }

    registry.add(name, value, noteId, paragraphId, false);
  }

  @Override
  public void angularObjectRemove(String name, String noteId, String paragraphId)
          throws InterpreterRPCException, TException{
    AngularObjectRegistry registry = interpreterGroup.getAngularObjectRegistry();
    registry.remove(name, noteId, paragraphId, false);
  }

  @Override
  public List<String> resourcePoolGetAll() throws InterpreterRPCException, TException{
    LOGGER.debug("Request resourcePoolGetAll from ZeppelinServer");
    List<String> result = new LinkedList<>();

    if (resourcePool == null) {
      return result;
    }

    ResourceSet resourceSet = resourcePool.getAll(false);
    for (Resource r : resourceSet) {
      result.add(r.toJson());
    }
    return result;
  }

  @Override
  public boolean resourceRemove(String noteId, String paragraphId, String resourceName)
          throws InterpreterRPCException, TException{
    DistributedResourcePool pool = requireResourcePool();
    Resource resource = pool.remove(noteId, paragraphId, resourceName);
    return resource != null;
  }

  @Override
  public ByteBuffer resourceGet(String noteId, String paragraphId, String resourceName)
          throws InterpreterRPCException, TException {
    LOGGER.debug("Request remote resource read");
    DistributedResourcePool pool = requireResourcePool();
    Resource resource = pool.get(noteId, paragraphId, resourceName, false);

    if (resource == null || resource.get() == null) {
      return serializeResourceResponse(null);
    }
    if (!resource.isSerializable()) {
      LOGGER.warn("Remote resource response is not serializable");
      throw ResourceResponseErrors.unavailable();
    }
    return serializeResourceResponse(resource.get());
  }

  @Override
  public ByteBuffer resourceInvokeMethod(
      String noteId, String paragraphId, String resourceName, String invokeMessage)
      throws InterpreterRPCException {
    DistributedResourcePool pool = requireResourcePool();
    InvokeResourceMethodEventMessage message =
        InvokeResourceMethodEventMessage.fromJson(invokeMessage);
    try {
      message.validate();
    } catch (ClassNotFoundException e) {
      throw ResourceResponseErrors.unavailable();
    }
    Resource resource = pool.get(noteId, paragraphId, resourceName, false);
    if (resource == null || resource.get() == null) {
      return serializeResourceResponse(null);
    } else {
      try {
        Object o = resource.get();
        Object ret = ResourceResponseMethodInvoker.invoke(
            o, message.methodName, message.getParamTypes(), message.getValidatedParams());
        if (message.shouldPutResultIntoResourcePool()) {
          // if return resource name is specified,
          // then put result into resource pool
          // and return the Resource class instead of actual return object.
          pool.put(
              noteId,
              paragraphId,
              message.returnResourceName,
              ret);

          Resource returnValResource =
              pool.get(noteId, paragraphId, message.returnResourceName);
          return serializeResourceResponse(returnValResource);
        } else {
          // if return resource name is not specified,
          // then return serialized result
          return serializeResourceResponse(ret);
        }
      } catch (Exception e) {
        LOGGER.error("Remote resource method invocation failed");
        throw ResourceResponseErrors.unavailable();
      }
    }
  }

  private DistributedResourcePool requireResourcePool() throws InterpreterRPCException {
    if (resourcePool == null) {
      LOGGER.warn("Remote resource operation rejected before interpreter creation");
      throw ResourceResponseErrors.unavailable();
    }
    return resourcePool;
  }

  private ByteBuffer serializeResourceResponse(Object value) throws InterpreterRPCException {
    try {
      return ResourceResponseSerializer.serializeResourceResponse(value);
    } catch (IOException | RuntimeException e) {
      LOGGER.error("Remote resource response serialization failed");
      throw ResourceResponseErrors.unavailable();
    }
  }

  @Override
  public void angularRegistryPush(String registryAsString) throws InterpreterRPCException, TException {
    try {
      Map<String, Map<String, AngularObject>> deserializedRegistry = gson
          .fromJson(registryAsString,
              new TypeToken<Map<String, Map<String, AngularObject>>>() {
              }.getType());
      interpreterGroup.getAngularObjectRegistry().setRegistry(deserializedRegistry);
    } catch (Exception e) {
      LOGGER.info("Exception in RemoteInterpreterServer while angularRegistryPush, nolock", e);
    }
  }

}
