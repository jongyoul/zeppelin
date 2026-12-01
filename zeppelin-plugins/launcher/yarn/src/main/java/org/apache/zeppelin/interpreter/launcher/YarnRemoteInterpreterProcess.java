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

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.io.FileUtils;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FSDataOutputStream;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.FileUtil;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.fs.permission.FsPermission;
import org.apache.hadoop.mapreduce.MRJobConfig;
import org.apache.hadoop.yarn.api.ApplicationConstants;
import org.apache.hadoop.yarn.api.protocolrecords.GetNewApplicationResponse;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.ApplicationSubmissionContext;
import org.apache.hadoop.yarn.api.records.ContainerLaunchContext;
import org.apache.hadoop.yarn.api.records.LocalResource;
import org.apache.hadoop.yarn.api.records.LocalResourceType;
import org.apache.hadoop.yarn.api.records.LocalResourceVisibility;
import org.apache.hadoop.yarn.api.records.Priority;
import org.apache.hadoop.yarn.api.records.Resource;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;
import org.apache.hadoop.yarn.client.api.YarnClient;
import org.apache.hadoop.yarn.client.api.YarnClientApplication;
import org.apache.hadoop.yarn.conf.YarnConfiguration;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.apache.hadoop.yarn.exceptions.YarnException;
import org.apache.hadoop.yarn.util.ConverterUtils;
import org.apache.hadoop.yarn.util.Records;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;


/**
 * Start interpreter in yarn container.
 */
public class YarnRemoteInterpreterProcess extends RemoteInterpreterProcess {

  private static final Logger LOGGER = LoggerFactory.getLogger(YarnRemoteInterpreterProcess.class);

  private String host;
  private int port = -1;
  private final ZeppelinConfiguration zConf;
  private final InterpreterLaunchContext launchContext;
  private final Properties properties;
  private final Map<String, String> envs;
  private String callbackToken;
  private String commandToken;
  private AtomicBoolean isYarnAppRunning = new AtomicBoolean(false);
  private String errorMessage;

  /************** Hadoop related **************************/
  private Configuration hadoopConf;
  private FileSystem fs;
  private FileSystem localFs;
  private YarnClient yarnClient;
  private ApplicationId appId;
  private ApplicationSubmissionContext stagedApplicationContext;
  private volatile String providerIdentity;
  private volatile boolean applicationRetired;
  private volatile boolean applicationStagingCompleted;
  private volatile boolean applicationSubmissionCommitted;
  private final String providerAuthority;
  private volatile long launchDeadlineNanos;
  private volatile long launchAdmissionDeadlineNanos;
  private Path stagingDir;
  private Path remoteCredentialPath;
  private Path remoteCredentialReadyPath;
  private volatile ProviderOperationDeadline.PendingOperationException
      pendingBootstrapPublication;
  private volatile ProviderOperationDeadline.PendingOperationException pendingClientStartup;
  private volatile ProviderOperationDeadline.PendingOperationException pendingFileSystemConnection;
  private volatile ProviderOperationDeadline.PendingOperationException
      pendingLocalFileSystemConnection;
  private volatile ProviderOperationDeadline.PendingOperationException pendingApplicationAllocation;
  private volatile ProviderOperationDeadline.PendingOperationException pendingApplicationStaging;
  private volatile ProviderOperationDeadline.PendingOperationException pendingApplicationSubmission;
  private volatile ProviderOperationDeadline.PendingOperationException pendingStagingDeletion;
  private volatile ProviderOperationDeadline.PendingOperationException pendingStagingInspection;
  private volatile ProviderOperationDeadline.PendingOperationException pendingClientShutdown;
  private volatile boolean clientStartupAttempted;
  private volatile boolean clientStarted;

  // App files are world-wide readable and owner writable -> rw-r--r--
  private static final FsPermission APP_FILE_PERMISSION =
          FsPermission.createImmutable(Short.parseShort("644", 8));
  private static final FsPermission CREDENTIAL_FILE_PERMISSION =
          FsPermission.createImmutable(Short.parseShort("600", 8));
  private static final FsPermission STAGING_DIRECTORY_PERMISSION =
          FsPermission.createImmutable(Short.parseShort("700", 8));

  public YarnRemoteInterpreterProcess(
          InterpreterLaunchContext launchContext,
          Properties properties,
          Map<String, String> envs,
          int connectTimeout,
          int connectionPoolSize,
          ZeppelinConfiguration zConf) throws IOException {
    super(connectTimeout,
            connectionPoolSize,
            launchContext.getIntpEventServerHost(),
            launchContext.getIntpEventServerPort());
    this.zConf = zConf;
    this.launchContext = launchContext;
    this.properties = properties;
    this.envs = new HashMap<>(envs);
    this.callbackToken = this.envs.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    this.commandToken = this.envs.remove(InterpreterRpcSasl.COMMAND_TOKEN_ENV);
    this.hadoopConf = YarnInterpreterProviderAuthority.configuration(properties);
    this.providerAuthority = YarnInterpreterProviderAuthority.authority(
        (YarnConfiguration) this.hadoopConf);
    this.launchDeadlineNanos = deadlineAfterMillis(connectTimeout);
    long nowNanos = System.nanoTime();
    long remainingNanos = Math.max(1, launchDeadlineNanos - nowNanos);
    long retirementReserveNanos = Math.min(
        TimeUnit.MILLISECONDS.toNanos(500), Math.max(1, remainingNanos / 4));
    this.launchAdmissionDeadlineNanos = Math.max(
        nowNanos + 1, launchDeadlineNanos - retirementReserveNanos);
    int providerTimeoutMillis = ProviderOperationDeadline.remainingMillis(
        launchAdmissionDeadlineNanos);
    this.hadoopConf.setInt("ipc.client.connect.timeout", providerTimeoutMillis);
    this.hadoopConf.setInt("ipc.client.rpc-timeout.ms", providerTimeoutMillis);
    this.hadoopConf.setInt("ipc.client.connect.max.retries.on.timeouts", 0);
    this.hadoopConf.setInt("yarn.client.failover-retries-on-socket-timeouts", 0);
    yarnClient = YarnClient.createYarnClient();
    yarnClient.init(this.hadoopConf);
  }

  @Override
  public void processStarted(int port, String host) {
    this.port = port;
    this.host = host;
  }

  @Override
  public String getErrorMessage() {
    return this.errorMessage;
  }

  @Override
  public String getInterpreterGroupId() {
    return launchContext.getInterpreterGroupId();
  }

  @Override
  public String getInterpreterSettingName() {
    return launchContext.getInterpreterSettingName();
  }

  @Override
  public void start(String userName) throws IOException {
    if (callbackToken == null || !callbackToken.matches("[A-Za-z0-9_-]{43}")
        || commandToken == null || !commandToken.matches("[A-Za-z0-9_-]{43}")) {
      throw new IOException("Yarn interpreter bootstrap credentials are unavailable");
    }
    try {
      initializeProviderClients();
      LOGGER.info("Submitting zeppelin-interpreter app to yarn");
      final YarnClientApplication yarnApplication;
      try {
        yarnApplication = ProviderOperationDeadline.call(
            launchAdmissionDeadlineNanos, "YARN application allocation",
            () -> yarnClient.createApplication());
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingApplicationAllocation = e;
        throw e;
      }
      final GetNewApplicationResponse appResponse = yarnApplication.getNewApplicationResponse();
      this.appId = appResponse.getApplicationId();
      providerIdentity = "yarn-allocated:" + appId;
      setProviderAuthority(providerAuthority);
      // The ResourceManager-assigned application ID is the durable operation identity. Persist it
      // before staging or submission so a timed-out submit can be reconciled without guessing from
      // application names or caller-supplied labels.
      admitProviderIdentity();
      ApplicationSubmissionContext appContext = yarnApplication.getApplicationSubmissionContext();
      ApplicationSubmissionContext initialContext = appContext;
      providerIdentity = "yarn-staging:" + appId;
      admitProviderIdentity();
      try {
        appContext = ProviderOperationDeadline.call(
            launchAdmissionDeadlineNanos, "YARN application staging",
            () -> createApplicationSubmissionContext(initialContext));
        stagedApplicationContext = appContext;
        applicationStagingCompleted = true;
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingApplicationStaging = e;
        throw e;
      }
      String YARN_NODE_LABEL_EXPRESSION = "zeppelin.interpreter.yarn.node.label.expression";
      if(StringUtils.isNotEmpty(properties.getProperty(YARN_NODE_LABEL_EXPRESSION,""))) {
        appContext.setNodeLabelExpression(properties.getProperty(YARN_NODE_LABEL_EXPRESSION));
      }
      submitApplicationContext(launchAdmissionDeadlineNanos, false);

      ApplicationReport appReport = ProviderOperationDeadline.call(
          launchAdmissionDeadlineNanos, "YARN application startup inspection",
          () -> getApplicationReport(appId));
      while (appReport.getYarnApplicationState() != YarnApplicationState.FAILED &&
              appReport.getYarnApplicationState() != YarnApplicationState.FINISHED &&
              appReport.getYarnApplicationState() != YarnApplicationState.KILLED &&
              appReport.getYarnApplicationState() != YarnApplicationState.RUNNING) {
        LOGGER.info("Wait for zeppelin interpreter yarn app to be started");
        if (System.nanoTime() >= launchAdmissionDeadlineNanos) {
          ProviderOperationDeadline.run(
              launchDeadlineNanos, "Timed-out YARN application kill", () -> {
                yarnClient.killApplication(this.appId);
                return null;
              });
          throw new IOException("Launching zeppelin interpreter in yarn is time out, kill it now");
        }
        try {
          TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.SECONDS.toNanos(2),
              Math.max(1, launchAdmissionDeadlineNanos - System.nanoTime())));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Interrupted while waiting for YARN application startup", e);
        }
        appReport = ProviderOperationDeadline.call(
            launchAdmissionDeadlineNanos, "YARN application startup inspection",
            () -> getApplicationReport(appId));
      }

      if (appReport.getYarnApplicationState() != YarnApplicationState.RUNNING) {
        this.errorMessage = appReport.getDiagnostics();
        throw new Exception("Failed to submit application to YARN"
                + ", applicationId=" + appId
                + ", diagnostics=" + appReport.getDiagnostics());
      }
      providerIdentity = providerIdentity(appReport);
      if (providerIdentity == null) {
        throw new IOException(
            "YARN interpreter application has no stable attempt identity");
      }
      isYarnAppRunning.set(true);
      // Persist the exact non-secret app/attempt locator before credential staging is removed.
      // Only after this succeeds may the waiting container receive its bootstrap credential.
      admitProviderIdentity();
      try {
        ProviderOperationDeadline.run(
            launchAdmissionDeadlineNanos, "YARN bootstrap credential publication", () -> {
              publishBootstrapCredential();
              return null;
            });
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingBootstrapPublication = e;
        throw e;
      }
      awaitBootstrapCredentialConsumption(launchAdmissionDeadlineNanos);
      // Credential publication is part of the admitted provider bundle. A successful launch is
      // not complete until any timed-out publication has resolved and private staging is gone.
      reconcilePendingBootstrapPublication();
      revokeStaging(launchDeadlineNanos);
    } catch (Exception e) {
      LOGGER.error("Fail to launch yarn interpreter process", e);
      boolean terminal = false;
      try {
        retireLaunchBundle(launchDeadlineNanos);
        terminal = true;
      } catch (Exception cleanupFailure) {
        e.addSuppressed(cleanupFailure);
      }
      callbackToken = null;
      commandToken = null;
      if (terminal) {
        markProviderIdentityTerminal();
        notifyTermination();
      } else {
        notifyRetirementPending();
      }
      throw new IOException(e);
    }
  }

  private void initializeProviderClients() throws IOException {
    reconcilePendingClientStartup();
    if (!clientStarted) {
      clientStartupAttempted = true;
      try {
        ProviderOperationDeadline.run(
            launchAdmissionDeadlineNanos, "YARN client startup", () -> {
              yarnClient.start();
              return null;
            });
        clientStarted = true;
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingClientStartup = e;
        throw e;
      }
    }
    reconcilePendingFileSystemConnections();
    if (fs == null) {
      try {
        fs = ProviderOperationDeadline.call(
            launchAdmissionDeadlineNanos, "YARN filesystem connection",
            () -> FileSystem.get(hadoopConf));
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingFileSystemConnection = e;
        throw e;
      }
    }
    if (localFs == null) {
      try {
        localFs = ProviderOperationDeadline.call(
            launchAdmissionDeadlineNanos, "YARN local filesystem connection",
            () -> FileSystem.getLocal(hadoopConf));
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingLocalFileSystemConnection = e;
        throw e;
      }
    }
  }

  private void reconcilePendingClientStartup() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingClientStartup;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("YARN client startup remains pending");
    }
    try {
      pending.completedResult();
      clientStarted = true;
    } finally {
      pendingClientStartup = null;
    }
  }

  private void reconcilePendingFileSystemConnections() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingFileSystemConnection;
    if (pending != null) {
      if (!pending.isComplete()) {
        throw new IOException("YARN filesystem connection remains pending");
      }
      try {
        fs = (FileSystem) pending.completedResult();
      } finally {
        pendingFileSystemConnection = null;
      }
    }
    pending = pendingLocalFileSystemConnection;
    if (pending != null) {
      if (!pending.isComplete()) {
        throw new IOException("YARN local filesystem connection remains pending");
      }
      try {
        localFs = (FileSystem) pending.completedResult();
      } finally {
        pendingLocalFileSystemConnection = null;
      }
    }
  }

  private void reconcilePendingApplicationStaging() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingApplicationStaging;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("YARN application staging remains pending");
    }
    try {
      stagedApplicationContext = (ApplicationSubmissionContext) pending.completedResult();
      applicationStagingCompleted = true;
    } finally {
      pendingApplicationStaging = null;
    }
  }

  private void reconcilePendingApplicationAllocation() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingApplicationAllocation;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("YARN application allocation remains pending");
    }
    try {
      // Allocation alone creates no submitted application. The abandoned result is deliberately
      // not promoted into a launch after the caller has already entered retirement.
      pending.completedResult();
    } finally {
      pendingApplicationAllocation = null;
    }
  }

  private void reconcilePendingApplicationSubmission() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingApplicationSubmission;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("YARN application submission remains pending");
    }
    try {
      pending.completedResult();
      applicationSubmissionCommitted = true;
    } finally {
      pendingApplicationSubmission = null;
    }
  }

  private void submitApplicationContext(long deadlineNanos, boolean cleanup) throws IOException {
    reconcilePendingApplicationSubmission();
    if (applicationSubmissionCommitted) {
      return;
    }
    if (appId == null || !applicationStagingCompleted || stagedApplicationContext == null) {
      throw new IOException(
          "Allocated YARN application has no complete owned submission context");
    }
    if (!providerIdentity.startsWith("yarn-submitting:")) {
      providerIdentity = "yarn-submitting:" + appId;
      // Persist the phase transition before the first submit side effect. Recovery may accept
      // provider not-found as terminal for allocated/staging, but never for submitting.
      admitProviderIdentity();
    }
    try {
      if (cleanup) {
        ProviderOperationDeadline.runCleanup(
            deadlineNanos, "YARN application submission reconciliation", () -> {
              yarnClient.submitApplication(stagedApplicationContext);
              return null;
            });
      } else {
        ProviderOperationDeadline.run(
            deadlineNanos, "YARN application submission", () -> {
              yarnClient.submitApplication(stagedApplicationContext);
              return null;
            });
      }
      applicationSubmissionCommitted = true;
    } catch (ProviderOperationDeadline.PendingOperationException e) {
      pendingApplicationSubmission = e;
      throw e;
    }
  }

  private void killSubmittedApplication(long deadlineNanos) throws IOException {
    if (appId == null) {
      return;
    }
    ProviderOperationDeadline.runCleanup(
        deadlineNanos, "YARN pre-identity application kill", () -> {
      yarnClient.killApplication(appId);
      return null;
    });
    isYarnAppRunning.set(false);
  }

  private void revokeSubmittedApplication(long deadlineNanos) throws IOException {
    if (applicationRetired || appId == null) {
      applicationRetired = true;
      return;
    }
    if (providerIdentity == null) {
      killSubmittedApplication(deadlineNanos);
    } else {
      retireExactApplication(deadlineNanos);
      isYarnAppRunning.set(false);
    }
    applicationRetired = true;
  }

  private void reconcilePendingBootstrapPublication() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingBootstrapPublication;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("YARN bootstrap credential publication remains pending");
    }
    try {
      pending.completedResult();
    } finally {
      pendingBootstrapPublication = null;
    }
  }

  private void revokeStaging(long deadlineNanos) throws IOException {
    if (stagingDir == null) {
      return;
    }
    if (pendingStagingDeletion != null) {
      if (!pendingStagingDeletion.isComplete()) {
        throw new IOException("YARN staging revocation remains pending");
      }
      try {
        pendingStagingDeletion.completedResult();
      } finally {
        pendingStagingDeletion = null;
      }
    } else {
      try {
        ProviderOperationDeadline.callCleanup(
            deadlineNanos, "YARN staging revocation", () -> this.fs.delete(stagingDir, true));
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingStagingDeletion = e;
        throw e;
      }
    }
    boolean remains;
    if (pendingStagingInspection != null) {
      if (!pendingStagingInspection.isComplete()) {
        throw new IOException("YARN staging revocation verification remains pending");
      }
      try {
        remains = (Boolean) pendingStagingInspection.completedResult();
      } finally {
        pendingStagingInspection = null;
      }
    } else {
      try {
        remains = ProviderOperationDeadline.callCleanup(
            deadlineNanos, "YARN staging revocation verification", () -> this.fs.exists(stagingDir));
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingStagingInspection = e;
        throw e;
      }
    }
    if (remains) {
      throw new IOException(
          "YARN credential staging was not durably revoked; application remains blocked");
    }
    stagingDir = null;
    remoteCredentialPath = null;
    remoteCredentialReadyPath = null;
  }

  /** Retires the exact application, credential staging, and client as one provider bundle. */
  private void retireLaunchBundle(long deadlineNanos) throws IOException {
    IOException failure = null;
    try {
      reconcilePendingClientStartup();
      reconcilePendingFileSystemConnections();
      reconcilePendingApplicationAllocation();
    } catch (IOException e) {
      failure = e;
    }
    boolean stagingReconciled = false;
    try {
      reconcilePendingApplicationStaging();
      stagingReconciled = true;
    } catch (IOException e) {
      failure = appendFailure(failure, e);
    }
    boolean submissionReconciled = false;
    if (appId == null) {
      submissionReconciled = true;
    } else if (providerIdentity.startsWith("yarn-allocated:")
        || (providerIdentity.startsWith("yarn-staging:")
            && stagingReconciled && !applicationStagingCompleted)) {
      // No submit operation was started. Partial staging is still revoked below, but there is no
      // provider application to kill and provider not-found is not needed as proof.
      applicationRetired = true;
      submissionReconciled = true;
    } else if (stagingReconciled) {
      try {
        submitApplicationContext(deadlineNanos, true);
        submissionReconciled = true;
      } catch (IOException e) {
        failure = appendFailure(failure, e);
      }
    }
    if (submissionReconciled) {
      try {
        revokeSubmittedApplication(deadlineNanos);
      } catch (IOException e) {
        failure = appendFailure(failure, e);
      }
    }
    boolean publicationReconciled = false;
    try {
      reconcilePendingBootstrapPublication();
      publicationReconciled = true;
    } catch (IOException e) {
      failure = appendFailure(failure, e);
    }
    if (stagingReconciled && publicationReconciled) {
      try {
        revokeStaging(deadlineNanos);
      } catch (IOException e) {
        failure = appendFailure(failure, e);
      }
    }
    if (failure == null) {
      shutdownYarnClient(deadlineNanos);
      isYarnAppRunning.set(false);
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void shutdownYarnClient(long deadlineNanos) throws IOException {
    if (pendingClientShutdown != null) {
      if (!pendingClientShutdown.isComplete()) {
        throw new IOException("YARN client shutdown remains pending");
      }
      try {
        pendingClientShutdown.completedResult();
        clientStarted = false;
      } finally {
        pendingClientShutdown = null;
      }
      return;
    }
    if (!clientStartupAttempted) {
      return;
    }
    try {
      ProviderOperationDeadline.runCleanup(
          deadlineNanos, "YARN client shutdown", () -> {
            yarnClient.stop();
            return null;
          });
    } catch (ProviderOperationDeadline.PendingOperationException e) {
      pendingClientShutdown = e;
      throw e;
    }
    clientStarted = false;
  }

  private static IOException appendFailure(IOException current, IOException additional) {
    if (current == null) {
      return additional;
    }
    current.addSuppressed(additional);
    return current;
  }

  private ApplicationReport getApplicationReport(ApplicationId appId) throws YarnException, IOException {
    ApplicationReport report = yarnClient.getApplicationReport(appId);
    if (report.getYarnApplicationState() == null) {
      // The state can be null when the ResourceManager does not know about the app but the YARN
      // application history server has an incomplete entry for it. Treat this scenario as if the
      // application does not exist, since the final app status cannot be determined. This also
      // matches the behavior for this scenario if the history server was not configured.
      throw new ApplicationNotFoundException("YARN reports no state for application "
              + appId);
    }
    return report;
  }

  private ApplicationSubmissionContext createApplicationSubmissionContext(
          ApplicationSubmissionContext appContext) throws Exception {

    setResources(appContext);
    setPriority(appContext);
    setQueue(appContext);
    appContext.setApplicationId(appId);
    setApplicationName(appContext);
    appContext.setApplicationType("Zeppelin Interpreter");
    appContext.setMaxAppAttempts(1);

    ContainerLaunchContext amContainer = setUpAMLaunchContext();
    appContext.setAMContainerSpec(amContainer);
    appContext.setCancelTokensWhenComplete(true);
    return appContext;
  }

  private ContainerLaunchContext setUpAMLaunchContext() throws IOException {
    ContainerLaunchContext amContainer = Records.newRecord(ContainerLaunchContext.class);

    // Set the resources to localize
    this.stagingDir = new Path(fs.getHomeDirectory() + "/.zeppelinStaging", appId.toString());
    LOGGER.info("Use staging directory: {}", this.stagingDir);
    if (!fs.mkdirs(stagingDir, STAGING_DIRECTORY_PERMISSION)
        && !fs.getFileStatus(stagingDir).isDirectory()) {
      throw new IOException("Unable to create private YARN staging directory");
    }
    fs.setPermission(stagingDir, STAGING_DIRECTORY_PERMISSION);
    verifyRemoteOwnerAndPermission(stagingDir, STAGING_DIRECTORY_PERMISSION);
    Map<String, LocalResource> localResources = new HashMap<>();

    File interpreterZip = createInterpreterZip();
    Path srcPath = localFs.makeQualified(new Path(interpreterZip.toURI()));
    Path destPath = copyFileToRemote(stagingDir, srcPath, (short) 1);
    addResource(fs, destPath, localResources, LocalResourceType.ARCHIVE, "zeppelin");
    LOGGER.info("Add zeppelin archive: {}", destPath);
    FileUtils.forceDelete(interpreterZip);

    // TODO(zjffdu) Should not add interpreter specific logic here.
    if (launchContext.getInterpreterSettingGroup().equals("flink")) {
      File flinkZip = createFlinkZip();
      srcPath = localFs.makeQualified(new Path(flinkZip.toURI()));
      destPath = copyFileToRemote(stagingDir, srcPath, (short) 1);
      addResource(fs, destPath, localResources, LocalResourceType.ARCHIVE, "flink");
      FileUtils.forceDelete(flinkZip);

      String hiveConfDir = launchContext.getProperties().getProperty("HIVE_CONF_DIR");
      if (!StringUtils.isBlank(hiveConfDir)) {
        File hiveConfZipFile = createHiveConfZip(new File(hiveConfDir));
        srcPath = localFs.makeQualified(new Path(hiveConfZipFile.toURI()));
        destPath = copyFileToRemote(stagingDir, srcPath, (short) 1);
        addResource(fs, destPath, localResources, LocalResourceType.ARCHIVE, "hive_conf");
      }
    }

    String yarnDistArchives = launchContext.getProperties().getProperty("zeppelin.yarn.dist.archives");
    if (StringUtils.isNotBlank(yarnDistArchives)) {
      for (String distArchive : yarnDistArchives.split(",")) {
        URI distArchiveURI = null;
        try {
          distArchiveURI = new URI(distArchive);
        } catch (URISyntaxException e) {
          throw new IOException("Invalid uri: " + distArchive, e);
        }
        if ("file".equals(distArchiveURI.getScheme())) {
          // zeppelin.yarn.dist.archives is local file
          srcPath = localFs.makeQualified(new Path(distArchiveURI));
          destPath = copyFileToRemote(stagingDir, srcPath, (short) 1);
        } else {
          // zeppelin.yarn.dist.archives is files on any hadoop compatible file system
          destPath = new Path(removeFragment(distArchive));
        }
        String linkName = srcPath.getName();
        if (distArchiveURI.getFragment() != null) {
          linkName = distArchiveURI.getFragment();
        }
        addResource(fs, destPath, localResources, LocalResourceType.ARCHIVE, linkName);
      }
    }
    String yarnDistFiles = launchContext.getProperties().getProperty("zeppelin.yarn.dist.files");
    if (StringUtils.isNotBlank(yarnDistFiles)) {
      for (String localFile : yarnDistFiles.split(",")) {
        srcPath = localFs.makeQualified(new Path(localFile));
        destPath = copyFileToRemote(stagingDir, srcPath, (short) 1);
        addResource(fs, destPath, localResources, LocalResourceType.FILE, srcPath.getName());
        LOGGER.info("Add dist file: {}", destPath);
      }
    }

    remoteCredentialPath = new Path(stagingDir, "zeppelin-interpreter-credential");
    remoteCredentialReadyPath = new Path(stagingDir, "zeppelin-interpreter-credential.ready");

    amContainer.setLocalResources(localResources);

    // Setup the command to run the AM
    List<String> vargs = new ArrayList<>();
    vargs.add(ApplicationConstants.Environment.PWD.$() + "/zeppelin/bin/interpreter.sh");
    vargs.add("-d");
    vargs.add(ApplicationConstants.Environment.PWD.$() + "/zeppelin/interpreter/"
            + launchContext.getInterpreterSettingGroup());
    vargs.add("-c");
    vargs.add(launchContext.getIntpEventServerHost());
    vargs.add("-p");
    vargs.add(launchContext.getIntpEventServerPort() + "");
    vargs.add("-r");
    vargs.add(zConf.getInterpreterPortRange() + "");
    vargs.add("-i");
    vargs.add(launchContext.getInterpreterGroupId());
    vargs.add("-l");
    vargs.add(ApplicationConstants.Environment.PWD.$() + "/zeppelin/" +
            ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_LOCALREPO.getStringValue()
            + "/" + launchContext.getInterpreterSettingName());
    vargs.add("-g");
    vargs.add(launchContext.getInterpreterSettingName());

    vargs.add("1>" + ApplicationConstants.LOG_DIR_EXPANSION_VAR +
            File.separator + ApplicationConstants.STDOUT);
    vargs.add("2>" + ApplicationConstants.LOG_DIR_EXPANSION_VAR +
            File.separator + ApplicationConstants.STDERR);

    // Setup ContainerLaunchContext for AM container
    amContainer.setCommands(vargs);

    // pass the interpreter ENV to yarn container and also add hadoop jars to CLASSPATH
    populateHadoopClasspath(this.envs);
    if (this.launchContext.getInterpreterSettingGroup().equals("flink")) {
      // Update the flink related env because the all these are different in yarn container
      this.envs.put("FLINK_HOME", ApplicationConstants.Environment.PWD.$() + "/flink");
      this.envs.put("FLINK_CONF_DIR", ApplicationConstants.Environment.PWD.$() + "/flink/conf");
      this.envs.put("FLINK_LIB_DIR", ApplicationConstants.Environment.PWD.$() + "/flink/lib");
      this.envs.put("FLINK_PLUGINS_DIR", ApplicationConstants.Environment.PWD.$() + "/flink/plugins");
      this.envs.put("HIVE_CONF_DIR", ApplicationConstants.Environment.PWD.$() + "/hive_conf");
    }
    // set -Xmx
    int memory = Integer.parseInt(
            properties.getProperty("zeppelin.interpreter.yarn.resource.memory", "1024"));
    this.envs.put("ZEPPELIN_INTP_MEM", "-Xmx" + memory + "m");
    this.envs.put(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV,
        ApplicationConstants.Environment.PWD.$() + "/zeppelin-interpreter-credential");
    this.envs.put("ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_URI",
        fs.makeQualified(remoteCredentialPath).toString());
    this.envs.put("ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_READY_URI",
        fs.makeQualified(remoteCredentialReadyPath).toString());
    this.envs.put("ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_TIMEOUT_SECONDS",
        Long.toString(Math.max(1, TimeUnit.MILLISECONDS.toSeconds(getConnectTimeout()))));
    amContainer.setEnvironment(this.envs);

    return amContainer;
  }

  private String removeFragment(String path) {
    int pos = path.lastIndexOf("#");
    if (pos != -1) {
      return path.substring(0, pos);
    } else {
      return path;
    }
  }

  /**
   * Populate the classpath entry in the given environment map with any application
   * classpath specified through the Hadoop and Yarn configurations.
   */
  private void populateHadoopClasspath(Map<String, String> envs) {
    List<String> yarnClassPath = new ArrayList(Arrays.asList(getYarnAppClasspath()));
    List<String> mrClassPath = Arrays.asList(getMRAppClasspath());
    yarnClassPath.addAll(mrClassPath);
    if (LOGGER.isInfoEnabled()) {
      LOGGER.info("Adding hadoop classpath: {}", String.join(":", yarnClassPath));
    }
    for (String path : yarnClassPath) {
      String newValue = path;
      if (envs.containsKey(ApplicationConstants.Environment.CLASSPATH.name())) {
        newValue = envs.get(ApplicationConstants.Environment.CLASSPATH.name()) +
                ApplicationConstants.CLASS_PATH_SEPARATOR + newValue;
      }
      envs.put(ApplicationConstants.Environment.CLASSPATH.name(), newValue);
    }
    // set HADOOP_MAPRED_HOME explicitly, otherwise it won't work for hadoop3
    // see https://stackoverflow.com/questions/50719585/unable-to-run-mapreduce-wordcount
    this.envs.put("HADOOP_MAPRED_HOME", "${HADOOP_HOME}");
  }

  private String[] getYarnAppClasspath() {
    String[] classpaths = hadoopConf.getStrings(YarnConfiguration.YARN_APPLICATION_CLASSPATH);
    if (classpaths == null || classpaths.length == 0) {
      return getDefaultYarnApplicationClasspath();
    } else {
      return classpaths;
    }
  }

  private String[] getMRAppClasspath() {
    String[] classpaths = hadoopConf.getStrings("mapreduce.application.classpath");
    if (classpaths == null || classpaths.length == 0) {
      return getDefaultMRApplicationClasspath();
    } else {
      return classpaths;
    }
  }

  private String[] getDefaultYarnApplicationClasspath() {
    return YarnConfiguration.DEFAULT_YARN_APPLICATION_CLASSPATH;
  }

  private String[] getDefaultMRApplicationClasspath() {
    return org.apache.hadoop.util.StringUtils.getStrings(MRJobConfig.DEFAULT_MAPREDUCE_APPLICATION_CLASSPATH);
  }

  private void setResources(ApplicationSubmissionContext appContext) {
    int memory = Integer.parseInt(
            properties.getProperty("zeppelin.interpreter.yarn.resource.memory", "1024"));
    int memoryOverHead = Integer.parseInt(
            properties.getProperty("zeppelin.interpreter.yarn.resource.memoryOverhead", "384"));
    if (memoryOverHead < memory * 0.1) {
      memoryOverHead = 384;
    }
    int cores = Integer.parseInt(
            properties.getProperty("zeppelin.interpreter.yarn.resource.cores", "1"));
    final Resource resource = Resource.newInstance(memory + memoryOverHead, cores);
    appContext.setResource(resource);
  }

  private void setPriority(ApplicationSubmissionContext appContext) {
    Priority pri = Records.newRecord(Priority.class);
    pri.setPriority(1);
    appContext.setPriority(pri);
  }

  private void setQueue(ApplicationSubmissionContext appContext) {
    String queue = properties.getProperty("zeppelin.interpreter.yarn.queue", "default");
    appContext.setQueue(queue);
  }

  private void setApplicationName(ApplicationSubmissionContext appContext) {
    appContext.setApplicationName("Zeppelin Interpreter " + launchContext.getInterpreterGroupId());
  }

  /**
   * @param zos
   * @param srcFile
   * @param parentDirectoryName
   * @throws IOException
   */
  private void addFileToZipStream(ZipOutputStream zos,
                                  File srcFile,
                                  String parentDirectoryName) throws IOException {
    if (srcFile == null || !srcFile.exists()) {
      return;
    }

    String zipEntryName = srcFile.getName();
    if (parentDirectoryName != null && !parentDirectoryName.isEmpty()) {
      zipEntryName = parentDirectoryName + "/" + srcFile.getName();
    }

    if (srcFile.isDirectory()) {
      for (File file : srcFile.listFiles()) {
        addFileToZipStream(zos, file, zipEntryName);
      }
    } else {
      zos.putNextEntry(new ZipEntry(zipEntryName));
      Files.copy(srcFile.toPath(), zos);
      zos.closeEntry();
    }
  }

  /**
   *
   * Create zip file to interpreter.
   * The contents are all the stuff under ZEPPELIN_HOME/interpreter/{interpreter_name}
   * @return
   * @throws IOException
   */
  private File createInterpreterZip() throws IOException {
    File interpreterArchive = File.createTempFile("zeppelin_interpreter_", ".zip", Files.createTempDirectory("yarn_interpreter").toFile());
    try (ZipOutputStream interpreterZipStream = new ZipOutputStream(new FileOutputStream(interpreterArchive))) {
      interpreterZipStream.setLevel(0);

      String zeppelinHomeEnv = zConf.getZeppelinHome();
      if (org.apache.commons.lang3.StringUtils.isBlank(zeppelinHomeEnv)) {
        throw new IOException("ZEPPELIN_HOME is not specified");
      }
      File zeppelinHome = new File(zeppelinHomeEnv);
      File binDir = new File(zeppelinHome, "bin");
      addFileToZipStream(interpreterZipStream, binDir, null);

      File confDir = new File(zeppelinHome, "conf");
      addFileToZipStream(interpreterZipStream, confDir, null);

      File interpreterDir = new File(zeppelinHome, "interpreter/" + launchContext.getInterpreterSettingGroup());
      addFileToZipStream(interpreterZipStream, interpreterDir, "interpreter");

      File localRepoDir = new File(zConf.getInterpreterLocalRepoPath() + File.separator
              + launchContext.getInterpreterSettingName());
      if (localRepoDir.exists() && localRepoDir.isDirectory()) {
        LOGGER.debug("Adding localRepoDir {} to interpreter zip: ", localRepoDir.getAbsolutePath());
        addFileToZipStream(interpreterZipStream, localRepoDir, "local-repo");
      }

      // add zeppelin-interpreter-shaded jar
      File[] interpreterShadedFiles = new File(zeppelinHome, "interpreter").listFiles(
              file -> file.getName().startsWith("zeppelin-interpreter-shaded")
                      && file.getName().endsWith(".jar"));
      if (interpreterShadedFiles.length == 0) {
        throw new IOException("No zeppelin-interpreter-shaded jar found under " +
                zeppelinHome.getAbsolutePath() + "/interpreter");
      }
      if (interpreterShadedFiles.length > 1) {
        throw new IOException("More than 1 zeppelin-interpreter-shaded jars found under "
                + zeppelinHome.getAbsolutePath() + "/interpreter");
      }
      addFileToZipStream(interpreterZipStream, interpreterShadedFiles[0], "interpreter");

      interpreterZipStream.flush();
    }
    return interpreterArchive;
  }

  private File createFlinkZip() throws IOException {
    File flinkArchive = File.createTempFile("flink_", ".zip", Files.createTempDirectory("yarn_interpreter").toFile());
    try (ZipOutputStream flinkZipStream = new ZipOutputStream(new FileOutputStream(flinkArchive))) {
      flinkZipStream.setLevel(0);

      String flinkHomeEnv = envs.get("FLINK_HOME");
      File flinkHome = new File(flinkHomeEnv);
      if (!flinkHome.exists() || !flinkHome.isDirectory()) {
        throw new IOException("FLINK_HOME " + flinkHome.getAbsolutePath() +
                " doesn't exist or is not a directory.");
      }
      for (File file : flinkHome.listFiles()) {
        addFileToZipStream(flinkZipStream, file, null);
      }

      flinkZipStream.flush();
    }
    return flinkArchive;
  }

  private File createHiveConfZip(File hiveConfDir) throws IOException {
    File hiveConfArchive = File.createTempFile("hive_conf", ".zip", Files.createTempDirectory("yarn_interpreter").toFile());
    try (ZipOutputStream hiveConfZipStream = new ZipOutputStream(new FileOutputStream(hiveConfArchive))) {
      hiveConfZipStream.setLevel(0);

      if (!hiveConfDir.exists()) {
        throw new IOException("HIVE_CONF_DIR " + hiveConfDir.getAbsolutePath() + " doesn't exist");
      }
      for (File file : hiveConfDir.listFiles()) {
        addFileToZipStream(hiveConfZipStream, file, null);
      }

      hiveConfZipStream.flush();
    }
    return hiveConfArchive;
  }

  private Path copyFileToRemote(
          Path destDir,
          Path srcPath,
          Short replication) throws IOException {
    return copyFileToRemote(destDir, srcPath, replication, APP_FILE_PERMISSION);
  }

  private Path copyFileToRemote(
          Path destDir,
          Path srcPath,
          Short replication,
          FsPermission permission) throws IOException {
    FileSystem destFs = destDir.getFileSystem(hadoopConf);
    FileSystem srcFs = srcPath.getFileSystem(hadoopConf);

    Path destPath = new Path(destDir, srcPath.getName());
    LOGGER.info("Uploading resource {} to {}", srcPath, destPath);
    FileUtil.copy(srcFs, srcPath, destFs, destPath, false, hadoopConf);
    destFs.setReplication(destPath, replication);
    destFs.setPermission(destPath, permission);

    return destPath;
  }

  private Path copyCredentialToRemote(Path destDir, Path srcPath, short replication)
      throws IOException {
    FileSystem destFs = destDir.getFileSystem(hadoopConf);
    FileSystem srcFs = srcPath.getFileSystem(hadoopConf);
    if (!sameFileSystem(destFs, fs)) {
      throw new IOException("YARN credential destination filesystem changed");
    }
    Path destPath = new Path(destDir, srcPath.getName());
    if (destFs.exists(destPath)) {
      throw new IOException("Refusing to replace an existing YARN credential object");
    }
    long blockSize = destFs.getDefaultBlockSize(destPath);
    int bufferSize = hadoopConf.getInt("io.file.buffer.size", 4096);
    try (FSDataInputStream input = srcFs.open(srcPath);
         FSDataOutputStream output = destFs.create(destPath, CREDENTIAL_FILE_PERMISSION,
             false, bufferSize, replication, blockSize, null)) {
      byte[] buffer = new byte[Math.min(bufferSize, 16 * 1024)];
      int read;
      while ((read = input.read(buffer)) != -1) {
        if (read > 0) {
          output.write(buffer, 0, read);
        }
      }
      output.hsync();
    }
    verifyRemoteOwnerAndPermission(destPath, CREDENTIAL_FILE_PERMISSION);
    return destPath;
  }

  private void publishBootstrapCredential() throws IOException {
    if (remoteCredentialPath == null || remoteCredentialReadyPath == null
        || StringUtils.isAnyBlank(callbackToken, commandToken)) {
      throw new IOException("YARN bootstrap credential publication is unavailable");
    }
    java.nio.file.Path localCredentialDirectory =
        org.apache.zeppelin.util.FileUtils.createOwnerOnlyTempDirectory(
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir")),
            "zeppelin-yarn-credential-");
    java.nio.file.Path localCredential =
        localCredentialDirectory.resolve("zeppelin-interpreter-credential");
    try {
      org.apache.zeppelin.util.FileUtils.atomicWriteToFile(
          callbackToken + "\n" + commandToken + "\n", localCredential.toFile(),
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      Path srcPath = localFs.makeQualified(new Path(localCredential.toUri()));
      Path published = copyCredentialToRemote(stagingDir, srcPath, (short) 1);
      if (!published.equals(remoteCredentialPath)) {
        throw new IOException("YARN bootstrap credential destination changed");
      }
      try (FSDataOutputStream ready = fs.create(remoteCredentialReadyPath,
          CREDENTIAL_FILE_PERMISSION, false,
          hadoopConf.getInt("io.file.buffer.size", 4096), (short) 1,
          fs.getDefaultBlockSize(remoteCredentialReadyPath), null)) {
        ready.writeUTF("ready");
        ready.hsync();
      }
      verifyRemoteOwnerAndPermission(remoteCredentialReadyPath, CREDENTIAL_FILE_PERMISSION);
    } finally {
      callbackToken = null;
      commandToken = null;
      Files.deleteIfExists(localCredential);
      Files.deleteIfExists(localCredentialDirectory);
    }
  }

  private void awaitBootstrapCredentialConsumption(long deadlineNanos) throws IOException {
    while (System.nanoTime() < deadlineNanos) {
      boolean credentialExists = ProviderOperationDeadline.call(
          deadlineNanos, "YARN bootstrap credential inspection",
          () -> fs.exists(remoteCredentialPath));
      boolean readyExists = ProviderOperationDeadline.call(
          deadlineNanos, "YARN bootstrap readiness inspection",
          () -> fs.exists(remoteCredentialReadyPath));
      if (!credentialExists && !readyExists) {
        return;
      }
      try {
        Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(
            deadlineNanos - System.nanoTime()))));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while waiting for YARN credential consumption", e);
      }
    }
    throw new IOException("YARN bootstrap credential was not consumed before deadline");
  }

  private void verifyRemoteOwnerAndPermission(Path path, FsPermission expected)
      throws IOException {
    FileStatus status = fs.getFileStatus(path);
    String currentUser = UserGroupInformation.getCurrentUser().getShortUserName();
    if (!expected.equals(status.getPermission())
        || !currentUser.equals(status.getOwner())
        || !sameFileSystem(path.getFileSystem(hadoopConf), fs)) {
      throw new IOException("YARN secure staging ownership or filesystem identity changed");
    }
  }

  private static boolean sameFileSystem(FileSystem left, FileSystem right) {
    return left != null && right != null
        && java.util.Objects.equals(left.getUri().getScheme(), right.getUri().getScheme())
        && java.util.Objects.equals(left.getUri().getAuthority(), right.getUri().getAuthority());
  }

  private void addResource(
          FileSystem fs,
          Path destPath,
          Map<String, LocalResource> localResources,
          LocalResourceType resourceType,
          String link) throws IOException {
    addResource(fs, destPath, localResources, resourceType, link,
        LocalResourceVisibility.PUBLIC);
  }

  private void addResource(
          FileSystem fs,
          Path destPath,
          Map<String, LocalResource> localResources,
          LocalResourceType resourceType,
          String link,
          LocalResourceVisibility visibility) throws IOException {

    LOGGER.info("Add resource: {}, type: {}, link: {}", destPath, resourceType, link);
    FileStatus destStatus = fs.getFileStatus(destPath);
    LocalResource amJarRsrc = Records.newRecord(LocalResource.class);
    amJarRsrc.setType(resourceType);
    amJarRsrc.setVisibility(visibility);
    amJarRsrc.setResource(ConverterUtils.getYarnUrlFromPath(destPath));
    amJarRsrc.setTimestamp(destStatus.getModificationTime());
    amJarRsrc.setSize(destStatus.getLen());
    localResources.put(link, amJarRsrc);
  }

  @Override
  public void stop() {
    boolean terminal = false;
    long retirementDeadlineNanos = deadlineAfterMillis(getConnectTimeout());
    try {
      if (isRunning()) {
        LOGGER.info("Kill interpreter process");
        try {
          callRemoteFunction(client -> {
            client.shutdown();
            return null;
          });
        } catch (Exception e) {
          LOGGER.warn("ignore the exception when shutting down", e);
        }

        // Shutdown connection
        super.close();
      }

      retireLaunchBundle(retirementDeadlineNanos);
      terminal = true;
      LOGGER.info("Remote process terminated");
    } catch (IOException e) {
      throw new IllegalStateException(
          "YARN interpreter remains pending durable retirement", e);
    } finally {
      callbackToken = null;
      commandToken = null;
      if (terminal) {
        isYarnAppRunning.set(false);
        markProviderIdentityTerminal();
        notifyTermination();
      } else {
        notifyRetirementPending();
      }
    }
  }

  private void retireExactApplication(long deadlineNanos) throws IOException {
    IOException lastFailure = null;
    while (System.nanoTime() < deadlineNanos) {
      try {
        ApplicationReport report = ProviderOperationDeadline.callCleanup(
            deadlineNanos, "YARN application retirement inspection",
            () -> getApplicationReport(appId));
        YarnApplicationState state = report.getYarnApplicationState();
        if (state == YarnApplicationState.FAILED || state == YarnApplicationState.FINISHED
            || state == YarnApplicationState.KILLED) {
          return;
        }
        String observed = providerIdentity(report);
        if (!providerIdentity.startsWith("yarn-submitting:")
            && !StringUtils.equals(providerIdentity, observed)) {
          throw new IOException("YARN application attempt identity was replaced");
        }
        ProviderOperationDeadline.runCleanup(
            deadlineNanos, "YARN application retirement kill", () -> {
              yarnClient.killApplication(appId);
              return null;
            });
      } catch (IOException e) {
        if (causedByApplicationNotFound(e)) {
          throw new IOException(
              "YARN provider did not supply authoritative terminal proof", e);
        }
        lastFailure = e;
      }
      try {
        Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(
            deadlineNanos - System.nanoTime()))));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while retiring YARN application", e);
      }
    }
    throw lastFailure == null
        ? new IOException("YARN application did not reach terminal state before deadline")
        : lastFailure;
  }

  private static long deadlineAfterMillis(long timeoutMillis) {
    long now = System.nanoTime();
    long deadline = now + TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMillis));
    return deadline < now ? Long.MAX_VALUE : deadline;
  }

  private static boolean causedByApplicationNotFound(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof ApplicationNotFoundException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  @Override
  public String getHost() {
    return this.host;
  }

  @Override
  public int getPort() {
    return this.port;
  }

  @Override
  public boolean isAlive() {
    return isRunning();
  }

  @Override
  public boolean isRunning() {
    if (!isYarnAppRunning.get() || appId == null) {
      return false;
    }
    try {
      YarnApplicationState state = getApplicationReport(appId).getYarnApplicationState();
      boolean running = state == YarnApplicationState.ACCEPTED
          || state == YarnApplicationState.RUNNING;
      if (!running) {
        isYarnAppRunning.set(false);
        // A terminal application report proves the app stopped, but staging and client resources
        // still belong to the admitted incarnation. Let stop() reconcile them before tombstoning.
        notifyRetirementPending();
      }
      return running;
    } catch (Exception e) {
      LOGGER.warn("Unable to verify Yarn interpreter application state", e);
      return false;
    }
  }

  @Override
  public String getProviderIdentity() {
    return providerIdentity;
  }

  private String observeProviderIdentity() {
    if (appId == null) {
      return null;
    }
    try {
      return providerIdentity(getApplicationReport(appId));
    } catch (Exception e) {
      LOGGER.warn("Unable to establish Yarn interpreter application identity", e);
      return null;
    }
  }

  private static String providerIdentity(ApplicationReport report) {
    return report == null || report.getApplicationId() == null
        || report.getCurrentApplicationAttemptId() == null
        ? null : "yarn:" + report.getApplicationId() + ":"
            + report.getCurrentApplicationAttemptId();
  }

  @Override
  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    return expectedIdentity != null && expectedIdentity.equals(providerIdentity)
        && expectedIdentity.equals(observeProviderIdentity()) && isRunning()
        && isAuthenticatedCommandEndpointCurrent();
  }
}
