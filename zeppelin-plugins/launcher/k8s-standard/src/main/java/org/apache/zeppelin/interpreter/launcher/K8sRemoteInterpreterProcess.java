/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.zeppelin.interpreter.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterManagedProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.hubspot.jinjava.Jinjava;

import io.fabric8.kubernetes.api.model.APIResource;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PreconditionsBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMountBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.dsl.NamespaceListVisitFromServerGetDeleteRecreateWaitApplicable;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;

public class K8sRemoteInterpreterProcess extends RemoteInterpreterManagedProcess {
  private static final Logger LOGGER = LoggerFactory.getLogger(K8sRemoteInterpreterProcess.class);
  private static final int K8S_INTERPRETER_SERVICE_PORT = 12321;
  private final KubernetesClient client;
  private final String interpreterNamespace;
  private final String interpreterGroupName;
  private final File specTemplates;
  private final String containerImage;
  private final Properties properties;

  private final String podName;
  private final String sparkImage;

  // Pod Forward
  private final boolean portForward;
  private LocalPortForward localPortForward;

  private final boolean timeoutDuringPending;

  private final AtomicBoolean started = new AtomicBoolean(false);

  private static final String SPARK_DRIVER_MEMORY = "spark.driver.memory";
  private static final String SPARK_DRIVER_MEMORY_OVERHEAD = "spark.driver.memoryOverhead";
  private static final String SPARK_DRIVER_CORES = "spark.driver.cores";
  private static final String SPARK_CONTAINER_IMAGE = "zeppelin.k8s.spark.container.image";
  private static final String ENV_SERVICE_DOMAIN = "SERVICE_DOMAIN";
  private static final String ENV_ZEPPELIN_HOME = "ZEPPELIN_HOME";
  private static final String SPARK_DRIVER_DEFAULTJAVAOPTS = "spark.driver.defaultJavaOptions";
  private static final String SPARK_DRIVER_EXTRAJAVAOPTS = "spark.driver.extraJavaOptions";
  private static final String BOOTSTRAP_SECRET_SUFFIX = "-bootstrap";
  private static final String BOOTSTRAP_SECRET_VOLUME = "zeppelin-bootstrap-secret";
  private static final String BOOTSTRAP_WORK_VOLUME = "zeppelin-bootstrap-work";
  private static final String BOOTSTRAP_INIT_CONTAINER = "zeppelin-bootstrap-init";
  private static final String BOOTSTRAP_SOURCE_PATH = "/var/run/zeppelin/bootstrap-source";
  private static final String BOOTSTRAP_WORK_PATH = "/var/run/zeppelin/bootstrap";
  private static final String BOOTSTRAP_FILE_NAME = "credential";
  static final String INCARNATION_LABEL = "zeppelin.apache.org/interpreter-incarnation";
  static final String GROUP_LABEL = "zeppelin.apache.org/interpreter-group";

  private volatile String callbackToken;
  private volatile String commandToken;
  private volatile boolean bootstrapPodConfigured;
  private volatile boolean bootstrapSecretBound;
  private volatile String bootstrapPodUid;
  private volatile String bootstrapProviderIdentity;
  private volatile String observedProviderAuthority;
  private volatile long bootstrapBindingDeadlineNanos;
  private volatile long bootstrapAdmissionDeadlineNanos;
  private final List<K8sOwnedResourceRetirement.ResourceReceipt> admittedResources =
      new ArrayList<>();
  private volatile boolean manifestApplySubmitted;
  private volatile ProviderOperationDeadline.PendingOperationException pendingManifestApply;
  private volatile HasMetadata pendingManifestResource;
  private volatile ResourceDefinitionContext pendingManifestContext;
  private volatile boolean bootstrapSecretCreationSubmitted;
  private volatile ProviderOperationDeadline.PendingOperationException pendingBootstrapSecret;
  private volatile String bootstrapSecretUid;

  public K8sRemoteInterpreterProcess(
          KubernetesClient client,
          String interpreterNamespace,
          File specTemplates,
          String containerImage,
          String interpreterGroupId,
          String interpreterGroupName,
          String interpreterSettingName,
          Properties properties,
          Map<String, String> envs,
          String intpEventServerHost,
          int intpEventServerPort,
          boolean portForward,
          String sparkImage,
          int connectTimeout,
          int connectionPoolSize,
          boolean isUserImpersonatedForSpark,
          boolean timeoutDuringPending
  ) {
    super(intpEventServerPort,
          intpEventServerHost,
          String.format("%d:%d", K8S_INTERPRETER_SERVICE_PORT, K8S_INTERPRETER_SERVICE_PORT),
          "${ZEPPELIN_HOME}/interpreter/" + interpreterGroupName,
          "/tmp/local-repo",
          withoutBootstrapCredentials(envs),
          connectTimeout,
          connectionPoolSize,
          interpreterSettingName,
          interpreterGroupId,
          isUserImpersonatedForSpark);
    this.client = client;
    this.interpreterNamespace = interpreterNamespace;
    this.specTemplates = specTemplates;
    this.containerImage = containerImage;
    this.interpreterGroupName = interpreterGroupName;
    this.properties = properties;
    this.portForward = portForward;
    this.sparkImage = sparkImage;
    this.podName = K8sUtils.generateK8sName(interpreterGroupId, true);
    this.timeoutDuringPending = timeoutDuringPending;
    this.callbackToken = envs.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    this.commandToken = envs.remove(InterpreterRpcSasl.COMMAND_TOKEN_ENV);
  }

  private static Map<String, String> withoutBootstrapCredentials(Map<String, String> envs) {
    Map<String, String> sanitized = new HashMap<>(envs);
    sanitized.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    sanitized.remove(InterpreterRpcSasl.COMMAND_TOKEN_ENV);
    sanitized.remove(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV);
    return sanitized;
  }

  /**
   * @return Get interpreter pod name
   */
  public String getPodName() {
    return podName;
  }

  /**
   * @return Get namespace
   */
  public String getInterpreterNamespace() {
    return interpreterNamespace;
  }

  /**
   * Get the service account. If user does not set the service account from the interpreter settings, return default.
   * @return the service account
   */
  public String getServiceAccount(){
    if(properties.containsKey("zeppelin.k8s.interpreter.serviceAccount")){
      return properties.getProperty("zeppelin.k8s.interpreter.serviceAccount");
    }
    else{
      return "default";
    }
  }

  @Override
  public void start(String userName) throws IOException {
    Properties templateProperties = getTemplateBindings(userName);
    bootstrapPodConfigured = false;
    bootstrapSecretBound = false;
    bootstrapPodUid = null;
    bootstrapProviderIdentity = null;
    admittedResources.clear();
    manifestApplySubmitted = false;
    pendingManifestApply = null;
    pendingManifestResource = null;
    pendingManifestContext = null;
    bootstrapSecretCreationSubmitted = false;
    pendingBootstrapSecret = null;
    bootstrapSecretUid = null;
    long nowNanos = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1, getConnectTimeout()));
    bootstrapBindingDeadlineNanos = nowNanos + timeoutNanos;
    if (bootstrapBindingDeadlineNanos < nowNanos) {
      bootstrapBindingDeadlineNanos = Long.MAX_VALUE;
    }
    long remainingNanos = Math.max(1, bootstrapBindingDeadlineNanos - nowNanos);
    long retirementReserveNanos = Math.min(
        TimeUnit.MILLISECONDS.toNanos(500), Math.max(1, remainingNanos / 4));
    bootstrapAdmissionDeadlineNanos = Math.max(
        nowNanos + 1, bootstrapBindingDeadlineNanos - retirementReserveNanos);
    observedProviderAuthority = K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
        client, bootstrapAdmissionDeadlineNanos, "Kubernetes provider authority attestation",
        () -> K8sStandardInterpreterLauncher.providerAuthority(client, interpreterNamespace));
    bootstrapProviderIdentity = "k8s-name:" + interpreterNamespace + ":" + podName + ":"
        + getIncarnationId() + ":" + getServiceAccount();
    setProviderAuthority(observedProviderAuthority);
    admitProviderIdentity();
    try {
      // The Pod references a deliberately absent Secret and therefore cannot run its bootstrap
      // init container until the Secret is created for this exact provider-assigned Pod UID.
      apply(specTemplates, false, templateProperties);
      if (!bootstrapPodConfigured) {
        throw new IOException(
            "Kubernetes interpreter template did not define the expected interpreter pod");
      }
      if (!K8sOwnedResourceRetirement.isExactBundleLocator(bootstrapProviderIdentity)) {
        throw new IOException(
            "Kubernetes interpreter manifest did not return the exact interpreter Pod UID");
      }
      String admittedBundleBeforeSecret = bootstrapProviderIdentity;
      markBootstrapSecretCreationPending();
      Secret createdSecret;
      try {
        bootstrapSecretCreationSubmitted = true;
        createdSecret = K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
            client, bootstrapAdmissionDeadlineNanos, "Kubernetes bootstrap secret creation",
            this::createBootstrapSecretForPod);
      } catch (ProviderOperationDeadline.CapacityExhaustedException e) {
        // Submission never began, so the exact pre-secret bundle remains authoritative.
        bootstrapSecretCreationSubmitted = false;
        bootstrapProviderIdentity = admittedBundleBeforeSecret;
        admitProviderIdentity();
        throw e;
      } catch (ProviderOperationDeadline.PendingOperationException e) {
        pendingBootstrapSecret = e;
        throw e;
      }
      admitCreatedBootstrapSecret(createdSecret);
    } catch (IOException | RuntimeException e) {
      try {
        retireStartupPod(bootstrapBindingDeadlineNanos);
        markProviderIdentityTerminal();
      } catch (IOException | RuntimeException cleanupFailure) {
        e.addSuppressed(cleanupFailure);
      }
      deleteBootstrapSecret(bootstrapBindingDeadlineNanos);
      callbackToken = null;
      commandToken = null;
      processStopped("Kubernetes interpreter startup failed: " + e.getMessage());
      throw e;
    }

    // special handling if we doesn't want timeout the process during lifecycle phase pending
    if (!timeoutDuringPending) {
      // WATCH
      PodPhaseWatcher podWatcher = new PodPhaseWatcher(
          phase -> StringUtils.equalsAnyIgnoreCase(phase, "Succeeded", "Failed", "Running"));
      try {
        K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
            client, bootstrapAdmissionDeadlineNanos, "Kubernetes interpreter pod watch", () -> {
              try (Watch watch = client.pods().inNamespace(interpreterNamespace)
                  .withName(podName).watch(podWatcher)) {
                podWatcher.getCountDownLatch().await();
              }
              return null;
            });
      } catch (IOException e) {
        try {
          retireStartupPod(bootstrapBindingDeadlineNanos);
          markProviderIdentityTerminal();
        } catch (IOException cleanupFailure) {
          e.addSuppressed(cleanupFailure);
        }
        deleteBootstrapSecret(bootstrapBindingDeadlineNanos);
        callbackToken = null;
        commandToken = null;
        processStopped("Kubernetes interpreter pod watch failed: " + e.getMessage());
        throw e;
      }
    }

    // wait until interpreter send started message through thrift rpc
    synchronized (started) {
      while (!started.get() && !Thread.currentThread().isInterrupted()) {
        long admissionRemainingNanos = bootstrapAdmissionDeadlineNanos - System.nanoTime();
        if (admissionRemainingNanos <= 0) {
          IOException timeout = new IOException(
              "Launching zeppelin interpreter on Kubernetes exceeded its admission deadline");
          try {
            retireStartupPod(bootstrapBindingDeadlineNanos);
            markProviderIdentityTerminal();
          } catch (IOException cleanupFailure) {
            timeout.addSuppressed(cleanupFailure);
          }
          deleteBootstrapSecret(bootstrapBindingDeadlineNanos);
          callbackToken = null;
          commandToken = null;
          processStopped("The start process exceeded its absolute provider deadline");
          throw timeout;
        }
        try {
          long waitMillis = TimeUnit.NANOSECONDS.toMillis(admissionRemainingNanos);
          int waitNanos = (int) (admissionRemainingNanos
              - TimeUnit.MILLISECONDS.toNanos(waitMillis));
          started.wait(waitMillis, waitNanos);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          IOException interrupted = new IOException(
              "Interrupted while waiting for the Kubernetes interpreter to start", e);
          try {
            retireStartupPod(bootstrapBindingDeadlineNanos);
            markProviderIdentityTerminal();
          } catch (IOException cleanupFailure) {
            interrupted.addSuppressed(cleanupFailure);
          }
          deleteBootstrapSecret(bootstrapBindingDeadlineNanos);
          callbackToken = null;
          commandToken = null;
          processStopped("The Kubernetes interpreter start was interrupted");
          throw interrupted;
        }
      }
    }
  }

  @Override
  public void stop() {
    long nowNanos = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1, getConnectTimeout()));
    long retirementDeadlineNanos = nowNanos + timeoutNanos;
    if (retirementDeadlineNanos < nowNanos) {
      retirementDeadlineNanos = Long.MAX_VALUE;
    }
    boolean terminal = false;
    // Closing the authenticated command clients is non-blocking. Pod deletion then uses the one
    // caller budget and a UID precondition; no name-based fallback can delete an ABA replacement.
    super.close();
    try {
      retireExactPod(retirementDeadlineNanos);
      terminal = true;
    } catch (IOException | RuntimeException e) {
      LOGGER.warn("Kubernetes interpreter remains pending durable retirement", e);
    } finally {
      deleteBootstrapSecret(retirementDeadlineNanos);
      callbackToken = null;
      commandToken = null;
    }
    if (portForward && localPortForward != null) {
      LOGGER.info("Stopping Port Forwarding");
      try {
        localPortForward.close();
      } catch (IOException e) {
        LOGGER.info("Error on closing Port Forwarding", e);
      }
    }
    if (terminal) {
      markProviderIdentityTerminal();
      notifyTermination();
    } else {
      notifyRetirementPending();
    }
    if (!terminal) {
      throw new IllegalStateException(
          "Kubernetes interpreter remains pending durable retirement");
    }
  }

  private void retireExactPod(long deadlineNanos) throws IOException {
    reconcilePendingManifestApply();
    reconcilePendingBootstrapSecret();
    if (!manifestApplySubmitted) {
      return;
    }
    if (bootstrapSecretCreationSubmitted
        && bootstrapProviderIdentity != null
        && bootstrapProviderIdentity.startsWith("k8s-secret-pending:")) {
      throw new IOException(
          "Kubernetes bootstrap Secret outcome is unknown without its provider UID");
    }
    if (bootstrapProviderIdentity != null
        && (bootstrapProviderIdentity.startsWith("k8s-resource-pending:")
            || bootstrapProviderIdentity.startsWith("k8s-first-pending:")
            || bootstrapProviderIdentity.startsWith("k8s-partial-pending:")
            || bootstrapProviderIdentity.startsWith("k8s-name:"))) {
      throw new IOException(
          "Kubernetes manifest outcome is unknown without a provider-returned resource UID");
    }
    if (!K8sOwnedResourceRetirement.isExactRetirementLocator(bootstrapProviderIdentity)) {
      throw new IOException(
          "Kubernetes manifest outcome is unknown without provider-returned resource UIDs");
    }
    K8sOwnedResourceRetirement.retire(client, bootstrapProviderIdentity, deadlineNanos);
  }

  private void retireStartupPod(long deadlineNanos) throws IOException {
    retireExactPod(deadlineNanos);
  }

  private void reconcilePendingManifestApply() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingManifestApply;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("Kubernetes interpreter manifest apply remains pending");
    }
    HasMetadata requested = pendingManifestResource;
    ResourceDefinitionContext context = pendingManifestContext;
    Object result = pending.completedResult();
    if (requested == null || context == null || !(result instanceof HasMetadata)) {
      throw new IOException(
          "Kubernetes manifest create completed without an exact resource result");
    }
    admitCreatedResource(requested, (HasMetadata) result, context);
    pendingManifestApply = null;
    pendingManifestResource = null;
    pendingManifestContext = null;
  }

  private void admitCreatedResource(HasMetadata requested,
                                    HasMetadata created,
                                    ResourceDefinitionContext context)
      throws IOException {
    if (requested == null || requested.getMetadata() == null || created == null
        || created.getMetadata() == null || context == null
        || StringUtils.isAnyBlank(created.getMetadata().getUid(), created.getMetadata().getName(),
            created.getMetadata().getResourceVersion(), created.getApiVersion(), created.getKind())
        || (context.isNamespaceScoped()
            && !interpreterNamespace.equals(created.getMetadata().getNamespace()))
        || (!context.isNamespaceScoped()
            && StringUtils.isNotBlank(created.getMetadata().getNamespace()))
        || !requested.getMetadata().getName().equals(created.getMetadata().getName())
        || !requested.getApiVersion().equals(created.getApiVersion())
        || !requested.getKind().equals(created.getKind())) {
      throw new IOException("Kubernetes create result does not match the requested resource");
    }
    boolean serviceAccountMismatch = false;
    String locatorServiceAccount = getServiceAccount();
    K8sOwnedResourceRetirement.ResourceReceipt receipt =
        K8sOwnedResourceRetirement.receipt(created, interpreterNamespace, context);
    admittedResources.add(receipt);
    if (created instanceof Pod && podName.equals(created.getMetadata().getName())) {
      Pod exactPod = (Pod) created;
      if (exactPod.getSpec() == null
          || StringUtils.isBlank(exactPod.getSpec().getServiceAccountName())) {
        throw new IOException(
            "Kubernetes interpreter Pod has no provider-observed service account");
      }
      serviceAccountMismatch =
          !getServiceAccount().equals(exactPod.getSpec().getServiceAccountName());
      bootstrapPodUid = created.getMetadata().getUid();
    }
    if (bootstrapPodUid == null) {
      bootstrapProviderIdentity = K8sOwnedResourceRetirement.partialLocatorFromReceipts(
          interpreterNamespace, getServiceAccount(), admittedResources);
    } else {
      bootstrapProviderIdentity = K8sOwnedResourceRetirement.exactLocatorFromReceipts(
          interpreterNamespace, podName, bootstrapPodUid, locatorServiceAccount,
          admittedResources);
    }
    // Persist this provider-returned UID before submitting the next manifest resource.
    admitProviderIdentity();
    if (serviceAccountMismatch) {
      throw new IOException(
          "Kubernetes interpreter Pod does not use the configured service account");
    }
  }

  private void markManifestResourceCreationPending(
      HasMetadata requested, ResourceDefinitionContext context) throws IOException {
    if (admittedResources.isEmpty()) {
      if (!(requested instanceof Pod)) {
        bootstrapProviderIdentity = "k8s-first-pending:" + interpreterNamespace + ":"
            + podName + ":" + getIncarnationId() + ":" + getServiceAccount() + ":"
            + K8sOwnedResourceRetirement.pendingResourceDescriptor(requested, context);
        admitProviderIdentity();
      }
      // For the Pod itself, the initial k8s-name record already identifies the pending request.
      return;
    }
    if (bootstrapProviderIdentity.startsWith("k8s-partial:")) {
      bootstrapProviderIdentity = bootstrapProviderIdentity.replaceFirst(
          "^k8s-partial:", "k8s-partial-pending:");
    } else if (bootstrapProviderIdentity.startsWith("k8s:")) {
      bootstrapProviderIdentity = bootstrapProviderIdentity.replaceFirst(
          "^k8s:", "k8s-resource-pending:");
    } else {
      throw new IOException("Kubernetes resource creation is already pending reconciliation");
    }
    admitProviderIdentity();
  }

  private HasMetadata createManifestResource(
      HasMetadata requested, ResourceDefinitionContext context) throws IOException {
    String admittedIdentityBeforeCreate = bootstrapProviderIdentity;
    boolean previouslySubmittedResource = manifestApplySubmitted;
    markManifestResourceCreationPending(requested, context);
    pendingManifestResource = requested;
    pendingManifestContext = context;
    HasMetadata created;
    try {
      manifestApplySubmitted = true;
      created = K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
          client, bootstrapAdmissionDeadlineNanos, "Kubernetes interpreter resource creation",
          () -> createProviderResource(requested, context));
    } catch (ProviderOperationDeadline.CapacityExhaustedException e) {
      // Submission never began. Restore only the exact state that was durable immediately before
      // this resource; an already-created partial bundle remains subject to exact UID retirement.
      manifestApplySubmitted = previouslySubmittedResource;
      pendingManifestResource = null;
      pendingManifestContext = null;
      bootstrapProviderIdentity = admittedIdentityBeforeCreate;
      admitProviderIdentity();
      throw e;
    } catch (ProviderOperationDeadline.PendingOperationException e) {
      pendingManifestApply = e;
      throw e;
    }
    admitCreatedResource(requested, created, context);
    pendingManifestResource = null;
    pendingManifestContext = null;
    return created;
  }

  private HasMetadata createProviderResource(
      HasMetadata requested, ResourceDefinitionContext context) {
    if (requested instanceof GenericKubernetesResource) {
      GenericKubernetesResource generic = (GenericKubernetesResource) requested;
      if (context.isNamespaceScoped()) {
        return client.genericKubernetesResources(context).inNamespace(interpreterNamespace)
            .resource(generic).create();
      }
      return client.genericKubernetesResources(context).resource(generic).create();
    }
    if (context.isNamespaceScoped()) {
      return client.resource(requested).inNamespace(interpreterNamespace).create();
    }
    return client.resource(requested).create();
  }

  private void markBootstrapSecretCreationPending() throws IOException {
    if (!K8sOwnedResourceRetirement.isExactBundleLocator(bootstrapProviderIdentity)) {
      throw new IOException("Kubernetes exact resource admission is unavailable");
    }
    bootstrapProviderIdentity = bootstrapProviderIdentity.replaceFirst(
        "^k8s:", "k8s-secret-pending:");
    // Persist the exact resources plus an unresolved Secret operation before its create request.
    admitProviderIdentity();
  }

  private void reconcilePendingBootstrapSecret() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingBootstrapSecret;
    if (pending == null) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("Kubernetes bootstrap Secret creation remains pending");
    }
    Object result = pending.completedResult();
    if (!(result instanceof Secret)) {
      throw new IOException(
          "Kubernetes bootstrap Secret creation completed without an exact provider result");
    }
    admitCreatedBootstrapSecret((Secret) result);
    pendingBootstrapSecret = null;
  }

  private void admitCreatedBootstrapSecret(Secret created) throws IOException {
    if (created == null || created.getMetadata() == null
        || StringUtils.isBlank(created.getMetadata().getUid())
        || created.getMetadata().getOwnerReferences() == null
        || created.getMetadata().getOwnerReferences().stream()
            .noneMatch(reference -> bootstrapPodUid.equals(reference.getUid()))) {
      throw new IOException("Kubernetes bootstrap Secret lacks exact provider ownership");
    }
    admittedResources.add(K8sOwnedResourceRetirement.receipt(
        created, interpreterNamespace, ResourceDefinitionContext.fromResourceType(Secret.class)));
    bootstrapSecretUid = created.getMetadata().getUid();
    bootstrapProviderIdentity = K8sOwnedResourceRetirement.exactLocatorFromReceipts(
        interpreterNamespace, podName, bootstrapPodUid, getServiceAccount(), admittedResources);
    admitProviderIdentity();
    callbackToken = null;
    commandToken = null;
    synchronized (started) {
      bootstrapSecretBound = true;
      started.notifyAll();
    }
  }

  @Override
  public boolean isAlive() {
    final String podPhase = getPodPhase();
    boolean alive = "Pending".equalsIgnoreCase(podPhase) || "Running".equalsIgnoreCase(podPhase);
    if (!alive && started.get()) {
      // Pod terminal state is not bundle terminal proof: Services, launcher-created RBAC,
      // Ingress, and Secret resources must still be retired by their exact provider UIDs.
      processStopped("Interpreter pod exited with phase " + podPhase);
    }
    return alive;
  }

  @Override
  public boolean isRunning() {
    return "Running".equalsIgnoreCase(getPodPhase()) && started.get();
  }

  @Override
  public String getProviderIdentity() {
    return bootstrapProviderIdentity;
  }

  @VisibleForTesting
  String observeProviderIdentity() {
    try {
      Pod pod = client.pods().inNamespace(interpreterNamespace).withName(podName).get();
      return providerIdentity(pod);
    } catch (Exception e) {
      LOGGER.warn("Unable to establish interpreter pod identity", e);
      return null;
    }
  }

  @Override
  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    String observedPodIdentity = observeProviderIdentity();
    return expectedIdentity != null && expectedIdentity.equals(bootstrapProviderIdentity)
        && observedPodIdentity != null && expectedIdentity.startsWith(observedPodIdentity + ":")
        && K8sOwnedResourceRetirement.isExactBundleLocator(expectedIdentity) && isAlive()
        && isAuthenticatedCommandEndpointCurrent();
  }

  private static String providerIdentity(Pod pod) {
    if (pod == null || pod.getMetadata() == null || pod.getSpec() == null
        || StringUtils.isAnyBlank(pod.getMetadata().getUid(), pod.getMetadata().getNamespace(),
            pod.getMetadata().getName(), pod.getSpec().getServiceAccountName())) {
      return null;
    }
    return "k8s:" + pod.getMetadata().getNamespace() + ":"
        + pod.getMetadata().getName() + ":" + pod.getMetadata().getUid() + ":"
        + pod.getSpec().getServiceAccountName();
  }

  public String getPodPhase() {
    try {
      Pod pod = client.pods().inNamespace(interpreterNamespace).withName(podName).get();
      if (pod != null) {
        PodStatus status = pod.getStatus();
        if (status != null) {
          return status.getPhase();
        }
      }
    } catch (Exception e) {
      LOGGER.error("Can't get pod phase", e);
    }
    return "Unknown";
  }
  /**
   * Apply spec file(s) in the path.
   * @param path Path to the K8s resources
   * @param delete set to true, the K8s resources are deleted
   * @param templateProperties properties to enrich the template
   */
  List<HasMetadata> apply(File path, boolean delete, Properties templateProperties)
      throws IOException {
    if (delete) {
      throw new IOException("Name-based Kubernetes template deletion is not supported");
    }
    List<HasMetadata> objects = loadManifestObjects(path, templateProperties);
    List<ManifestResource> manifestResources = new ArrayList<>();
    Map<String, ResourceDefinitionContext> contexts = new HashMap<>();
    Set<String> resourceKeys = new HashSet<>();
    int expectedPods = 0;
    for (HasMetadata object : objects) {
      if (object.getMetadata() == null || StringUtils.isBlank(object.getMetadata().getName())
          || StringUtils.isAnyBlank(object.getApiVersion(), object.getKind())) {
        throw new IOException("Kubernetes interpreter resource has incomplete metadata");
      }
      if (StringUtils.isNotBlank(object.getMetadata().getNamespace())
          && !interpreterNamespace.equals(object.getMetadata().getNamespace())) {
        throw new IOException("Kubernetes interpreter resource targets another namespace");
      }
      String contextKey = object.getApiVersion() + "\u0000" + object.getKind();
      ResourceDefinitionContext context = contexts.get(contextKey);
      if (context == null) {
        context = resolveResourceContext(object);
        contexts.put(contextKey, context);
      }
      if (context.isNamespaceScoped()) {
        object.getMetadata().setNamespace(interpreterNamespace);
      } else if (StringUtils.isNotBlank(object.getMetadata().getNamespace())) {
        throw new IOException("Cluster-scoped Kubernetes resource declares a namespace");
      }
      K8sOwnedResourceRetirement.validateRequestedResource(
          object, interpreterNamespace, context);
      String resourceKey = object.getApiVersion() + "\u0000" + context.getPlural() + "\u0000"
          + object.getMetadata().getName();
      if (!resourceKeys.add(resourceKey)) {
        throw new IOException("Kubernetes interpreter manifest contains a duplicate resource");
      }
      if (object instanceof Pod) {
        if (!podName.equals(object.getMetadata().getName())) {
          throw new IOException("Kubernetes interpreter manifest contains an unexpected Pod");
        }
        expectedPods++;
      }
      if (object.getMetadata().getLabels() == null) {
        object.getMetadata().setLabels(new HashMap<>());
      }
      object.getMetadata().getLabels().put(INCARNATION_LABEL, getIncarnationId());
      object.getMetadata().getLabels().put(GROUP_LABEL, getInterpreterGroupLabel());
      if (object instanceof Pod && podName.equals(object.getMetadata().getName())) {
        configureBootstrap((Pod) object);
        bootstrapPodConfigured = true;
      }
      manifestResources.add(new ManifestResource(object, context));
    }
    if (expectedPods != 1) {
      throw new IOException("Kubernetes interpreter manifest must contain exactly one interpreter Pod");
    }
    List<HasMetadata> receiptResources = new ArrayList<>();
    List<ResourceDefinitionContext> receiptContexts = new ArrayList<>();
    for (ManifestResource resource : manifestResources) {
      receiptResources.add(resource.resource);
      receiptContexts.add(resource.context);
    }
    K8sOwnedResourceRetirement.validateReceiptCapacity(
        interpreterNamespace, podName, getServiceAccount(), getBootstrapSecretName(),
        receiptResources, receiptContexts);
    List<HasMetadata> created = new ArrayList<>();
    for (ManifestResource resource : manifestResources) {
      created.add(createManifestResource(resource.resource, resource.context));
    }
    return created;
  }

  private ResourceDefinitionContext resolveResourceContext(HasMetadata resource)
      throws IOException {
    ResourceDefinitionContext context;
    if (resource instanceof GenericKubernetesResource) {
      APIResourceList discovered = K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
          client, bootstrapAdmissionDeadlineNanos, "Kubernetes resource discovery",
          () -> client.getApiResources(resource.getApiVersion()));
      if (discovered == null || discovered.getResources() == null
          || !resource.getApiVersion().equals(discovered.getGroupVersion())) {
        throw new IOException("Kubernetes provider did not return the requested API group/version");
      }
      APIResource matched = null;
      for (APIResource candidate : discovered.getResources()) {
        if (candidate != null && resource.getKind().equals(candidate.getKind())
            && StringUtils.isNotBlank(candidate.getName())
            && candidate.getName().indexOf('/') < 0) {
          if (matched != null) {
            throw new IOException("Kubernetes provider returned an ambiguous resource GVR");
          }
          matched = candidate;
        }
      }
      if (matched == null || matched.getNamespaced() == null) {
        throw new IOException("Kubernetes provider did not discover the requested resource GVR");
      }
      context = ResourceDefinitionContext.fromApiResource(resource.getApiVersion(), matched);
    } else {
      context = ResourceDefinitionContext.fromResourceType(resource.getClass());
    }
    validateResourceContext(resource, context);
    return context;
  }

  private static void validateResourceContext(
      HasMetadata resource, ResourceDefinitionContext context) throws IOException {
    if (context == null || StringUtils.isAnyBlank(
        context.getVersion(), context.getPlural(), context.getKind())
        || !resource.getKind().equals(context.getKind())) {
      throw new IOException("Kubernetes resource GVR is incomplete");
    }
    String apiVersion = StringUtils.isBlank(context.getGroup())
        ? context.getVersion() : context.getGroup() + "/" + context.getVersion();
    if (!resource.getApiVersion().equals(apiVersion)) {
      throw new IOException("Kubernetes resource GVR does not match its rendered apiVersion");
    }
  }

  private static final class ManifestResource {
    private final HasMetadata resource;
    private final ResourceDefinitionContext context;

    private ManifestResource(HasMetadata resource, ResourceDefinitionContext context) {
      this.resource = resource;
      this.context = context;
    }
  }

  private List<HasMetadata> loadManifestObjects(File path, Properties templateProperties)
      throws IOException {
    if (path.getName().startsWith(".") || path.isHidden() || path.getName().endsWith("~")) {
      LOGGER.info("Skip {}", path.getAbsolutePath());
      return new ArrayList<>();
    }
    if (path.isDirectory()) {
      File[] files = path.listFiles();
      if (files == null) {
        throw new IOException("Unable to list Kubernetes interpreter templates");
      }
      Arrays.sort(files);
      List<HasMetadata> created = new ArrayList<>();
      for (File f : files) {
        created.addAll(loadManifestObjects(f, templateProperties));
      }
      return created;
    } else if (path.isFile()) {
      K8sSpecTemplate specTemplate = new K8sSpecTemplate();
      specTemplate.loadProperties(templateProperties);
      String template = specTemplate.render(path);
      NamespaceListVisitFromServerGetDeleteRecreateWaitApplicable<HasMetadata> k8sObjects =
          client.load(IOUtils.toInputStream(template, StandardCharsets.UTF_8));
      List<HasMetadata> objects = k8sObjects.get();
      LOGGER.info("Load {} with {} K8s Objects", path.getAbsolutePath(), objects.size());
      LOGGER.debug(template);
      return objects;
    } else {
      LOGGER.error("Can't apply {}", path.getAbsolutePath());
      return new ArrayList<>();
    }
  }

  private Secret createBootstrapSecretForPod() throws IOException {
    if (callbackToken == null || !callbackToken.matches("[A-Za-z0-9_-]{43}")
        || commandToken == null || !commandToken.matches("[A-Za-z0-9_-]{43}")) {
      throw new IOException("Kubernetes interpreter bootstrap credentials are unavailable");
    }
    Pod pod;
    try {
      pod = client.pods().inNamespace(interpreterNamespace).withName(podName).get();
    } catch (RuntimeException e) {
      throw new IOException("Unable to observe the Kubernetes interpreter pod identity", e);
    }
    if (pod == null || pod.getMetadata() == null
        || StringUtils.isBlank(pod.getMetadata().getUid())) {
      throw new IOException(
          "Kubernetes bootstrap secret cannot be bound to the interpreter pod identity");
    }
    String podUid = pod.getMetadata().getUid();
    String providerIdentity = providerIdentity(pod);
    String admittedPodBundle = bootstrapProviderIdentity == null ? null
        : bootstrapProviderIdentity.replaceFirst("^k8s-secret-pending:", "k8s:");
    if (providerIdentity == null || !podUid.equals(bootstrapPodUid)
        || admittedPodBundle == null || !admittedPodBundle.startsWith(providerIdentity + ":")) {
      throw new IOException(
          "Kubernetes bootstrap identity does not match the admitted Pod UID");
    }
    OwnerReference owner = new OwnerReferenceBuilder()
        .withApiVersion("v1")
        .withKind("Pod")
        .withName(podName)
        .withUid(podUid)
        .withController(false)
        .withBlockOwnerDeletion(false)
        .build();
    String content = callbackToken + "\n" + commandToken + "\n";
    Secret secret = new SecretBuilder()
        .withNewMetadata()
          .withName(getBootstrapSecretName())
          .withNamespace(interpreterNamespace)
          .addToLabels(INCARNATION_LABEL, getIncarnationId())
          .addToLabels(GROUP_LABEL, getInterpreterGroupLabel())
        .endMetadata()
        .withType("Opaque")
        .withImmutable(true)
        .addToData(BOOTSTRAP_FILE_NAME, Base64.getEncoder().encodeToString(
            content.getBytes(StandardCharsets.UTF_8)))
        .build();
    secret.getMetadata().setOwnerReferences(java.util.Collections.singletonList(owner));
    try {
      Secret created = client.secrets().inNamespace(interpreterNamespace)
          .resource(secret).create();
      if (created == null || created.getMetadata() == null
          || created.getMetadata().getOwnerReferences() == null
          || created.getMetadata().getOwnerReferences().stream()
              .noneMatch(reference -> podUid.equals(reference.getUid()))) {
        throw new IOException(
            "Kubernetes bootstrap secret owner identity was not preserved");
      }
      return created;
    } catch (IOException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IOException(
          "Unable to create the pod-bound one-time Kubernetes bootstrap secret", e);
    }
  }

  private void configureBootstrap(Pod pod) throws IOException {
    if (pod.getSpec() == null || pod.getSpec().getContainers() == null) {
      throw new IOException("Kubernetes interpreter pod has no containers");
    }
    Container interpreter = pod.getSpec().getContainers().stream()
        .filter(container -> interpreterGroupName.equalsIgnoreCase(container.getName()))
        .findFirst()
        .orElseThrow(() -> new IOException(
            "Kubernetes interpreter container is missing from the pod template"));
    if (interpreter.getEnv() == null) {
      interpreter.setEnv(new ArrayList<>());
    }
    if (interpreter.getEnv().stream().anyMatch(env ->
        InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV.equals(env.getName())
            || RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV.equals(env.getName())
            || InterpreterRpcSasl.COMMAND_TOKEN_ENV.equals(env.getName()))) {
      throw new IOException("Kubernetes template overrides secure bootstrap credentials");
    }
    interpreter.getEnv().add(new EnvVarBuilder()
        .withName(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV)
        .withValue(BOOTSTRAP_WORK_PATH + "/" + BOOTSTRAP_FILE_NAME)
        .build());
    if (interpreter.getVolumeMounts() == null) {
      interpreter.setVolumeMounts(new ArrayList<>());
    }
    interpreter.getVolumeMounts().add(new VolumeMountBuilder()
        .withName(BOOTSTRAP_WORK_VOLUME)
        .withMountPath(BOOTSTRAP_WORK_PATH)
        .build());

    if (pod.getSpec().getInitContainers() == null) {
      pod.getSpec().setInitContainers(new ArrayList<>());
    }
    if (pod.getSpec().getInitContainers().stream().anyMatch(container ->
        BOOTSTRAP_INIT_CONTAINER.equals(container.getName()))) {
      throw new IOException("Kubernetes template overrides the secure bootstrap init container");
    }
    pod.getSpec().getInitContainers().add(new ContainerBuilder()
        .withName(BOOTSTRAP_INIT_CONTAINER)
        .withImage(containerImage)
        .withCommand("sh", "-c")
        .withArgs("umask 077; cp " + BOOTSTRAP_SOURCE_PATH + "/" + BOOTSTRAP_FILE_NAME
            + " " + BOOTSTRAP_WORK_PATH + "/" + BOOTSTRAP_FILE_NAME
            + "; chmod 600 " + BOOTSTRAP_WORK_PATH + "/" + BOOTSTRAP_FILE_NAME)
        .withVolumeMounts(
            new VolumeMountBuilder()
                .withName(BOOTSTRAP_SECRET_VOLUME)
                .withMountPath(BOOTSTRAP_SOURCE_PATH)
                .withReadOnly(true)
                .build(),
            new VolumeMountBuilder()
                .withName(BOOTSTRAP_WORK_VOLUME)
                .withMountPath(BOOTSTRAP_WORK_PATH)
                .build())
        .build());

    if (pod.getSpec().getVolumes() == null) {
      pod.getSpec().setVolumes(new ArrayList<>());
    }
    if (pod.getSpec().getVolumes().stream().anyMatch(volume ->
        BOOTSTRAP_SECRET_VOLUME.equals(volume.getName())
            || BOOTSTRAP_WORK_VOLUME.equals(volume.getName()))) {
      throw new IOException("Kubernetes template overrides secure bootstrap volumes");
    }
    pod.getSpec().getVolumes().add(new VolumeBuilder()
        .withName(BOOTSTRAP_SECRET_VOLUME)
        .withNewSecret()
          .withSecretName(getBootstrapSecretName())
          .withDefaultMode(0444)
        .endSecret()
        .build());
    pod.getSpec().getVolumes().add(new VolumeBuilder()
        .withName(BOOTSTRAP_WORK_VOLUME)
        .withNewEmptyDir()
        .endEmptyDir()
        .build());
  }

  private String getBootstrapSecretName() {
    String suffix = BOOTSTRAP_SECRET_SUFFIX + "-" + getIncarnationId();
    int maximumPodPrefixLength = 253 - suffix.length();
    return (podName.length() > maximumPodPrefixLength
        ? podName.substring(0, maximumPodPrefixLength) : podName) + suffix;
  }

  private String getInterpreterGroupLabel() {
    String label = K8sUtils.generateK8sLabelValue(getInterpreterGroupId());
    return StringUtils.isEmpty(label) ? "zeppelin" : label;
  }

  private String getInterpreterSettingLabel() {
    String label = K8sUtils.generateK8sLabelValue(getInterpreterSettingName());
    return StringUtils.isEmpty(label) ? "zeppelin" : label;
  }

  @VisibleForTesting
  void confirmBootstrapBindingForTesting() {
    synchronized (started) {
      bootstrapBindingDeadlineNanos = Long.MAX_VALUE;
      bootstrapAdmissionDeadlineNanos = Long.MAX_VALUE;
      bootstrapSecretBound = true;
      started.notifyAll();
    }
  }

  @VisibleForTesting
  void setBootstrapProviderIdentityForTesting(String providerIdentity) {
    bootstrapProviderIdentity = providerIdentity;
  }

  private void deleteBootstrapSecret(long deadlineNanos) {
    try {
      Secret secret = K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
          client, deadlineNanos, "Kubernetes bootstrap secret inspection",
          () -> client.secrets().inNamespace(interpreterNamespace)
              .withName(getBootstrapSecretName()).get());
      if (secret == null) {
        return;
      }
      String expectedUid = bootstrapPodUid;
      String expectedSecretUid = bootstrapSecretUid;
      if (StringUtils.isAnyBlank(expectedUid, expectedSecretUid)
          || secret.getMetadata() == null
          || !expectedSecretUid.equals(secret.getMetadata().getUid())
          || secret.getMetadata().getOwnerReferences() == null
          || secret.getMetadata().getOwnerReferences().stream()
              .noneMatch(reference -> expectedUid.equals(reference.getUid()))) {
        LOGGER.error("Refusing to delete a Kubernetes bootstrap secret with an unexpected owner");
        return;
      }
      K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
          client, deadlineNanos, "Kubernetes bootstrap secret deletion", () -> {
            DeleteOptions options = new DeleteOptionsBuilder()
                .withPreconditions(new PreconditionsBuilder()
                    .withUid(expectedSecretUid).build())
                .build();
            client.raw("/api/v1/namespaces/" + interpreterNamespace + "/secrets/"
                + getBootstrapSecretName(), "DELETE", options);
            return null;
          });
    } catch (IOException | RuntimeException e) {
      LOGGER.warn("Unable to delete one-time Kubernetes bootstrap secret", e);
    }
  }

  @VisibleForTesting
  Properties getTemplateBindings(String userName) {
    Properties k8sProperties = new Properties();

    // k8s template properties
    String userLabel = K8sUtils.generateK8sLabelValue(userName);
    if (StringUtils.isNotEmpty(userLabel)) {
      k8sProperties.put("zeppelin.k8s.interpreter.user", userLabel);
    }
    k8sProperties.put("zeppelin.k8s.interpreter.namespace", getInterpreterNamespace());
    k8sProperties.put("zeppelin.k8s.interpreter.pod.name", getPodName());
    k8sProperties.put("zeppelin.k8s.interpreter.pod.label",
        K8sUtils.generateK8sLabelValue(getPodName()));
    k8sProperties.put("zeppelin.k8s.interpreter.serviceAccount", getServiceAccount());
    k8sProperties.put("zeppelin.k8s.interpreter.container.name",
        interpreterGroupName.toLowerCase(Locale.ROOT));
    k8sProperties.put("zeppelin.k8s.interpreter.container.image", containerImage);
    k8sProperties.put("zeppelin.k8s.interpreter.group.id", getInterpreterGroupId());
    k8sProperties.put("zeppelin.k8s.interpreter.group.label", getInterpreterGroupLabel());
    k8sProperties.put("zeppelin.k8s.interpreter.group.name", interpreterGroupName);
    k8sProperties.put("zeppelin.k8s.interpreter.setting.name", getInterpreterSettingName());
    k8sProperties.put("zeppelin.k8s.interpreter.setting.label", getInterpreterSettingLabel());
    k8sProperties.put("zeppelin.k8s.interpreter.localRepo", getLocalRepoDir());
    k8sProperties.put("zeppelin.k8s.interpreter.rpc.portRange", getInterpreterPortRange());
    k8sProperties.put("zeppelin.k8s.server.rpc.service", intpEventServerHost);
    k8sProperties.put("zeppelin.k8s.server.rpc.portRange", intpEventServerPort);

    String serverNamespace = K8sUtils.getCurrentK8sNamespace();
    String interpreterNamespace = getInterpreterNamespace();
    //Set the owner reference (zeppelin-server pod) for garbage collection when zeppelin server and the zeppelin interpreter is in the same namespace (Kubernetes cannot specify an owner in different namespace).
    if (ownerUID() != null && ownerName() != null && StringUtils.equals(serverNamespace, interpreterNamespace)) {
      k8sProperties.put("zeppelin.k8s.server.uid", ownerUID());
      k8sProperties.put("zeppelin.k8s.server.pod.name", ownerName());
    }

    Map<String, String> k8sEnv = new HashMap<>(getEnv());
    // environment variables
    k8sEnv.put(ENV_SERVICE_DOMAIN, getEnv().getOrDefault(ENV_SERVICE_DOMAIN, System.getenv(ENV_SERVICE_DOMAIN) == null ? "local.zeppelin-project.org" : System.getenv(ENV_SERVICE_DOMAIN)));
    k8sEnv.put(ENV_ZEPPELIN_HOME, getEnv().getOrDefault(ENV_ZEPPELIN_HOME, System.getenv(ENV_ZEPPELIN_HOME)));

    if (isSpark()) {
      int webUiPort = 4040;
      k8sProperties.put("zeppelin.k8s.spark.container.image", sparkImage);

      // There is already initial value following --driver-java-options added in interpreter.sh
      // so we need to pass spark.driver.defaultJavaOptions and spark.driver.extraJavaOptions
      // as SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF env variable to build spark-submit command correctly.
      StringJoiner driverExtraJavaOpts = new StringJoiner(" ");
      if (properties.containsKey(SPARK_DRIVER_DEFAULTJAVAOPTS)) {
        driverExtraJavaOpts.add((String) properties.remove(SPARK_DRIVER_DEFAULTJAVAOPTS));
      }
      if (properties.containsKey(SPARK_DRIVER_EXTRAJAVAOPTS)) {
        driverExtraJavaOpts.add((String) properties.remove(SPARK_DRIVER_EXTRAJAVAOPTS));
      }
      if (driverExtraJavaOpts.length() > 0) {
        k8sEnv.put("SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF", driverExtraJavaOpts.toString());
      }

      if (isSparkOnKubernetes(properties)) {
        addSparkK8sProperties();
        k8sEnv.put("ZEPPELIN_SPARK_CONF", prepareZeppelinSparkConf(userName));
      }
      k8sEnv.put("SPARK_HOME", getEnv().getOrDefault("SPARK_HOME", "/spark"));

      // configure interpreter property "zeppelin.spark.uiWebUrl" if not defined, to enable spark ui through reverse proxy
      String webUrl = (String) properties.get("zeppelin.spark.uiWebUrl");
      if (StringUtils.isBlank(webUrl)) {
        webUrl = "//{{PORT}}-{{SERVICE_NAME}}.{{SERVICE_DOMAIN}}";
      }
      properties.put("zeppelin.spark.uiWebUrl",
          sparkUiWebUrlFromTemplate(
              webUrl,
              webUiPort,
              getPodName(),
              k8sEnv.get(ENV_SERVICE_DOMAIN)
          ));

      // configure interpreter property "zeppelin.k8s.spark.ingress.host" if not defined, to enable spark ui through ingress
      String ingressHost = (String) properties.get("zeppelin.k8s.spark.ingress.host");
      if (StringUtils.isBlank(ingressHost)) {
        ingressHost = "{{PORT}}-{{SERVICE_NAME}}.{{SERVICE_DOMAIN}}";
      }
      properties.put("zeppelin.k8s.spark.ingress.host",
          sparkUiWebUrlFromTemplate(
              ingressHost,
              webUiPort,
              getPodName(),
              k8sEnv.get(ENV_SERVICE_DOMAIN)
          ));

      // Resources of Interpreter Pod
      if (properties.containsKey(SPARK_DRIVER_MEMORY)) {
        String memory;
        if (properties.containsKey(SPARK_DRIVER_MEMORY_OVERHEAD)) {
          memory = K8sUtils.calculateSparkMemory(properties.getProperty(SPARK_DRIVER_MEMORY),
                                                 properties.getProperty(SPARK_DRIVER_MEMORY_OVERHEAD));
        } else {
          memory = K8sUtils.calculateMemoryWithDefaultOverhead(properties.getProperty(SPARK_DRIVER_MEMORY));
        }
        k8sProperties.put("zeppelin.k8s.interpreter.memory", memory);
      }
      if (properties.containsKey(SPARK_DRIVER_CORES)) {
        k8sProperties.put("zeppelin.k8s.interpreter.cores", properties.getProperty(SPARK_DRIVER_CORES));
      }
    }

    k8sProperties.put("zeppelin.k8s.envs", k8sEnv);

    // interpreter properties overrides the values
    k8sProperties.putAll(Maps.fromProperties(properties));
    return k8sProperties;
  }

  @VisibleForTesting
  String sparkUiWebUrlFromTemplate(String templateString, int port, String serviceName, String serviceDomain) {
    ImmutableMap<String, Object> binding = ImmutableMap.of(
        "PORT", port,
        "SERVICE_NAME", serviceName,
        ENV_SERVICE_DOMAIN, serviceDomain
    );

    ClassLoader oldCl = Thread.currentThread().getContextClassLoader();
    try {
      Thread.currentThread().setContextClassLoader(this.getClass().getClassLoader());
      Jinjava jinja = new Jinjava();
      return jinja.render(templateString, binding);
    } finally {
      Thread.currentThread().setContextClassLoader(oldCl);
    }
  }

  @VisibleForTesting
  boolean isSpark() {
    return "spark".equalsIgnoreCase(interpreterGroupName);
  }

  boolean isSparkOnKubernetes(Properties interpreterProperties) {
    String propertySparkMaster = (String) interpreterProperties.getOrDefault("spark.master", "");
    return propertySparkMaster.startsWith("k8s://");
  }

  @VisibleForTesting
  String prepareZeppelinSparkConf(String userName) {
    StringJoiner sparkConfSJ = new StringJoiner("|");
    if (isUserImpersonated() && !StringUtils.containsIgnoreCase(userName, "anonymous")) {
      sparkConfSJ.add("--proxy-user");
      sparkConfSJ.add(userName);
    }

    for (String key : properties.stringPropertyNames()) {
      String propValue = properties.getProperty(key);
      if (isSparkConf(key, propValue)) {
        sparkConfSJ.add("--conf");
        sparkConfSJ.add(key + "=" + propValue);
      }
    }

    return sparkConfSJ.toString();
  }

  private void addSparkK8sProperties() {
    properties.setProperty("spark.master", "k8s://https://kubernetes.default.svc");
    properties.setProperty("spark.submit.deployMode", "client");
    properties.setProperty("spark.kubernetes.namespace", getInterpreterNamespace());
    properties.setProperty("spark.kubernetes.driver.pod.name", getPodName());
    properties.setProperty("spark.kubernetes.container.image", properties.containsKey(SPARK_CONTAINER_IMAGE) ?
            properties.getProperty(SPARK_CONTAINER_IMAGE) : sparkImage);
    properties.setProperty("spark.driver.bindAddress", "0.0.0.0");
    properties.setProperty("spark.driver.host", getInterpreterPodDnsName());
    properties.setProperty("spark.driver.port", String.valueOf(getSparkDriverPort()));
    properties.setProperty("spark.blockManager.port", String.valueOf(getSparkBlockManagerPort()));
  }

  private String getInterpreterPodDnsName() {
    return String.format("%s.%s.svc",
        getPodName(), // service name and pod name is the same
        getInterpreterNamespace());
  }

  private boolean isSparkConf(String key, String value) {
    return !StringUtils.isEmpty(key) && key.startsWith("spark.") && !StringUtils.isEmpty(value);
  }

  /**
   * See xxx-interpreter-pod.yaml
   * @return SparkDriverPort
   */
  @VisibleForTesting
  int getSparkDriverPort() {
    return 22321;
  }

  /**
   * See xxx-interpreter-pod.yaml
   * @return Spark block manager port
   */
  @VisibleForTesting
  int getSparkBlockManagerPort() {
    return 22322;
  }


  /**
   * Get UID of owner (zeppelin-server pod) for garbage collection
   * https://kubernetes.io/docs/concepts/workloads/controllers/garbage-collection/
   */
  private String ownerUID() {
    return System.getenv("POD_UID");
  }

  private String ownerName() {
    return System.getenv("POD_NAME");
  }

  @Override
  public synchronized void prepareRegistrationEndpoint(String advertisedHost, int advertisedPort)
      throws IOException {
    if (portForward) {
      LOGGER.info("Starting Port Forwarding");
      if (localPortForward != null) {
        throw new IOException("Kubernetes interpreter port forwarding is already active");
      }
      int localForwardedPodPort =
          RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces();
      try {
        localPortForward = K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
            client, bootstrapAdmissionDeadlineNanos,
            "Kubernetes interpreter port forwarding", () ->
                client.pods().inNamespace(interpreterNamespace).withName(podName)
                    .portForward(K8S_INTERPRETER_SERVICE_PORT, localForwardedPodPort));
        observeRegistrationEndpoint("localhost", localForwardedPodPort);
      } catch (IOException | RuntimeException e) {
        abortRegistrationEndpointPreparation();
        throw new IOException("Unable to create a Kubernetes interpreter port forward", e);
      }
    } else {
      observeRegistrationEndpoint(getInterpreterPodDnsName(), advertisedPort);
    }
  }

  @Override
  public synchronized void abortRegistrationEndpointPreparation() {
    super.abortRegistrationEndpointPreparation();
    if (localPortForward != null) {
      try {
        localPortForward.close();
      } catch (IOException e) {
        LOGGER.warn("Unable to close an unauthenticated interpreter port forward", e);
      } finally {
        localPortForward = null;
      }
    }
  }

  @Override
  public void processStarted(int port, String host) {
    String preparedHost = getObservedCommandHost();
    int preparedPort = getObservedCommandPort();
    if (preparedHost == null || preparedPort < 1) {
      throw new IllegalStateException(
          "Kubernetes interpreter command endpoint was not authenticated");
    }
    synchronized (started) {
      while (!bootstrapSecretBound && !Thread.currentThread().isInterrupted()) {
        long remainingNanos = bootstrapAdmissionDeadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
          throw new IllegalStateException(
              "Kubernetes bootstrap secret was not bound to the pod identity");
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(started, remainingNanos);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(
              "Interrupted while binding the Kubernetes bootstrap identity", e);
        }
      }
    }
    deleteBootstrapSecret(bootstrapBindingDeadlineNanos);
    try {
      Secret remainingSecret = K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
          client, bootstrapBindingDeadlineNanos, "Kubernetes bootstrap revocation check",
          () -> client.secrets().inNamespace(interpreterNamespace)
              .withName(getBootstrapSecretName()).get());
      if (remainingSecret != null) {
        throw new IllegalStateException(
            "One-time Kubernetes bootstrap secret remained after authenticated registration");
      }
    } catch (IOException e) {
      throw new IllegalStateException(
          "Unable to prove Kubernetes bootstrap credential revocation", e);
    }
    super.processStarted(preparedPort, preparedHost);
    LOGGER.info("Interpreter pod created {}:{}", getHost(), getPort());
    synchronized (started) {
      started.set(true);
      started.notifyAll();
    }
  }

  @Override
  public String getErrorMessage() {
    return String.format("%s%n current PodPhase: %s", super.getErrorMessage(), getPodPhase());
  }
}
