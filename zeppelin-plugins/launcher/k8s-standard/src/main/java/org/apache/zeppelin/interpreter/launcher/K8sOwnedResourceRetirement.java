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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PreconditionsBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;

/** Retires only Kubernetes objects whose provider-returned UIDs were durably admitted. */
final class K8sOwnedResourceRetirement {
  private static final String LOCATOR_PREFIX = "k8s:";

  private K8sOwnedResourceRetirement() {
  }

  static String exactLocator(String namespace,
                             String podName,
                             String podUid,
                             String serviceAccount,
                             List<HasMetadata> resources) throws IOException {
    List<ResourceIdentity> identities = identities(namespace, resources);
    boolean exactPodPresent = false;
    for (ResourceIdentity identity : identities) {
      if ("Pod".equals(identity.kind) && podName.equals(identity.name)
          && podUid.equals(identity.uid)) {
        exactPodPresent = true;
      }
    }
    if (!exactPodPresent) {
      throw new IOException("Kubernetes identity bundle lacks the exact interpreter Pod");
    }
    String encoded = encode(identities);
    String locator = LOCATOR_PREFIX + namespace + ":" + podName + ":" + podUid + ":"
        + serviceAccount + ":" + encoded;
    // Leave room for the longer resource/Secret-pending prefixes used during creation.
    if (locator.length() > 2020) {
      throw new IOException("Kubernetes exact resource identity bundle is too large");
    }
    return locator;
  }

  /** Exact provider receipts created before the interpreter Pod itself was created. */
  static String partialLocator(String namespace,
                               String serviceAccount,
                               List<HasMetadata> resources) throws IOException {
    List<ResourceIdentity> identities = identities(namespace, resources);
    if (identities.stream().anyMatch(identity -> "Pod".equals(identity.kind))) {
      throw new IOException("Kubernetes partial identity unexpectedly contains a Pod");
    }
    String locator = "k8s-partial:" + namespace + ":" + serviceAccount + ":"
        + encode(identities);
    if (locator.length() > 2020) {
      throw new IOException("Kubernetes partial resource identity bundle is too large");
    }
    return locator;
  }

  private static List<ResourceIdentity> identities(String namespace,
                                                   List<HasMetadata> resources)
      throws IOException {
    if (resources == null || resources.isEmpty()) {
      throw new IOException("Kubernetes resource identity bundle is empty");
    }
    List<ResourceIdentity> identities = new ArrayList<>();
    for (HasMetadata resource : resources) {
      identities.add(ResourceIdentity.from(resource, namespace));
    }
    return identities;
  }

  private static String encode(List<ResourceIdentity> identities) throws IOException {
    StringBuilder plain = new StringBuilder();
    for (ResourceIdentity identity : identities) {
      if (plain.length() > 0) {
        plain.append('\n');
      }
      plain.append(identity.apiVersion).append('\t')
          .append(identity.plural).append('\t')
          .append(identity.kind).append('\t')
          .append(identity.name).append('\t')
          .append(identity.uid);
    }
    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
        plain.toString().getBytes(StandardCharsets.UTF_8));
    if (encoded.length() > 1600) {
      throw new IOException("Kubernetes exact resource identity bundle is too large");
    }
    return encoded;
  }

  static String pendingResourceDescriptor(HasMetadata resource) throws IOException {
    if (resource == null || resource.getMetadata() == null
        || resource.getApiVersion() == null || resource.getKind() == null
        || resource.getMetadata().getName() == null) {
      throw new IOException("Kubernetes pending resource identity is incomplete");
    }
    String plain = resource.getApiVersion() + "\t" + resource.getKind() + "\t"
        + resource.getMetadata().getName();
    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
        plain.getBytes(StandardCharsets.UTF_8));
    if (encoded.length() > 1024) {
      throw new IOException("Kubernetes pending resource identity is too large");
    }
    return encoded;
  }

  static void validateRequestedResource(HasMetadata resource, String namespace)
      throws IOException {
    if (resource == null || resource.getMetadata() == null
        || !namespace.equals(resource.getMetadata().getNamespace())) {
      throw new IOException("Kubernetes requested resource namespace is inconsistent");
    }
    new ResourceIdentity(resource.getApiVersion(), resource.getPlural(), resource.getKind(),
        resource.getMetadata().getName(), "pending-provider-uid");
  }

  static void retire(KubernetesClient client,
                     String locator,
                     long deadlineNanos) throws IOException {
    ParsedLocator parsed = parse(locator);
    while (System.nanoTime() < deadlineNanos) {
      List<ResourceIdentity> remaining = new ArrayList<>();
      for (ResourceIdentity identity : parsed.resources) {
        GenericKubernetesResource observed = observe(client, parsed.namespace, identity,
            deadlineNanos);
        if (observed != null && observed.getMetadata() != null
            && identity.uid.equals(observed.getMetadata().getUid())) {
          remaining.add(identity);
        }
      }
      if (remaining.isEmpty()) {
        return;
      }
      remaining.sort(Comparator.comparingInt(K8sOwnedResourceRetirement::retirementOrder));
      for (ResourceIdentity identity : remaining) {
        DeleteOptions options = new DeleteOptionsBuilder()
            .withPreconditions(new PreconditionsBuilder().withUid(identity.uid).build())
            .build();
        K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
            client, deadlineNanos, "Kubernetes exact resource deletion", () -> {
              client.raw(resourcePath(parsed.namespace, identity), "DELETE", options);
              return null;
            });
      }
      try {
        TimeUnit.MILLISECONDS.sleep(Math.min(100,
            ProviderOperationDeadline.remainingMillis(deadlineNanos)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while retiring Kubernetes resources", e);
      }
    }
    throw new IOException("Kubernetes exact resources did not terminate before deadline");
  }

  static boolean isExactBundleLocator(String locator) {
    try {
      return parse(locator).podPresent;
    } catch (IOException e) {
      return false;
    }
  }

  static boolean isExactRetirementLocator(String locator) {
    try {
      parse(locator);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private static GenericKubernetesResource observe(KubernetesClient client,
                                                    String namespace,
                                                    ResourceIdentity identity,
                                                    long deadlineNanos) throws IOException {
    ResourceDefinitionContext context = resourceContext(identity);
    return K8sStandardInterpreterLauncher.callProviderBeforeDeadline(
        client, deadlineNanos, "Kubernetes exact resource inspection",
        () -> client.genericKubernetesResources(context).inNamespace(namespace)
            .withName(identity.name).get());
  }

  private static ResourceDefinitionContext resourceContext(ResourceIdentity identity) {
    String group = "";
    String version = identity.apiVersion;
    int separator = identity.apiVersion.indexOf('/');
    if (separator >= 0) {
      group = identity.apiVersion.substring(0, separator);
      version = identity.apiVersion.substring(separator + 1);
    }
    return new ResourceDefinitionContext.Builder()
        .withGroup(group)
        .withVersion(version)
        .withPlural(identity.plural)
        .withKind(identity.kind)
        .withNamespaced(true)
        .build();
  }

  private static String resourcePath(String namespace, ResourceIdentity identity) {
    int separator = identity.apiVersion.indexOf('/');
    if (separator < 0) {
      return "/api/" + identity.apiVersion + "/namespaces/" + namespace + "/"
          + identity.plural + "/" + identity.name;
    }
    return "/apis/" + identity.apiVersion + "/namespaces/" + namespace + "/"
        + identity.plural + "/" + identity.name;
  }

  private static ParsedLocator parse(String locator) throws IOException {
    String[] fields = locator == null ? new String[0] : locator.split(":", -1);
    boolean full = fields.length == 6 && "k8s".equals(fields[0])
        && fields[1].matches("[a-z0-9.-]{1,253}")
        && fields[2].matches("[a-z0-9.-]{1,253}")
        && fields[3].matches("[A-Za-z0-9_.-]{1,256}")
        && fields[4].matches("[a-z0-9.-]{1,253}")
        && fields[5].matches("[A-Za-z0-9_-]{1,1600}");
    boolean partial = fields.length == 4 && "k8s-partial".equals(fields[0])
        && fields[1].matches("[a-z0-9.-]{1,253}")
        && fields[2].matches("[a-z0-9.-]{1,253}")
        && fields[3].matches("[A-Za-z0-9_-]{1,1600}");
    if (!full && !partial) {
      throw new IOException("Kubernetes exact resource locator is invalid");
    }
    byte[] decoded;
    try {
      decoded = Base64.getUrlDecoder().decode(fields[full ? 5 : 3]);
    } catch (IllegalArgumentException e) {
      throw new IOException("Kubernetes exact resource bundle is invalid", e);
    }
    List<ResourceIdentity> resources = new ArrayList<>();
    for (String line : new String(decoded, StandardCharsets.UTF_8).split("\\n", -1)) {
      String[] identity = line.split("\\t", -1);
      if (identity.length != 5) {
        throw new IOException("Kubernetes exact resource entry is invalid");
      }
      resources.add(new ResourceIdentity(
          identity[0], identity[1], identity[2], identity[3], identity[4]));
    }
    boolean podPresent = full && resources.stream().anyMatch(resource ->
        "Pod".equals(resource.kind) && fields[2].equals(resource.name)
            && fields[3].equals(resource.uid));
    if (full && !podPresent) {
      throw new IOException("Kubernetes exact resource locator lacks its Pod UID");
    }
    if (partial && resources.stream().anyMatch(resource -> "Pod".equals(resource.kind))) {
      throw new IOException("Kubernetes partial resource locator contains a Pod");
    }
    return new ParsedLocator(fields[1], resources, podPresent);
  }

  private static int retirementOrder(ResourceIdentity resource) {
    if ("RoleBinding".equals(resource.kind)) {
      return 0;
    }
    if ("Role".equals(resource.kind)) {
      return 1;
    }
    if ("ServiceAccount".equals(resource.kind)) {
      return 4;
    }
    return 2;
  }

  private static final class ParsedLocator {
    private final String namespace;
    private final List<ResourceIdentity> resources;
    private final boolean podPresent;

    private ParsedLocator(String namespace,
                          List<ResourceIdentity> resources,
                          boolean podPresent) {
      this.namespace = namespace;
      this.resources = resources;
      this.podPresent = podPresent;
    }
  }

  private static final class ResourceIdentity {
    private final String apiVersion;
    private final String plural;
    private final String kind;
    private final String name;
    private final String uid;

    private ResourceIdentity(String apiVersion,
                             String plural,
                             String kind,
                             String name,
                             String uid) throws IOException {
      if (apiVersion == null || !apiVersion.matches("[A-Za-z0-9.-]+(?:/[A-Za-z0-9.-]+)?")
          || plural == null || !plural.matches("[a-z0-9.-]{1,253}")
          || kind == null || !kind.matches("[A-Za-z][A-Za-z0-9]{0,127}")
          || name == null || !name.matches("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?")
          || uid == null || !uid.matches("[A-Za-z0-9_.-]{1,256}")) {
        throw new IOException("Kubernetes resource identity is incomplete");
      }
      this.apiVersion = apiVersion;
      this.plural = plural;
      this.kind = kind;
      this.name = name;
      this.uid = uid;
    }

    private static ResourceIdentity from(HasMetadata resource, String namespace)
        throws IOException {
      ObjectMeta metadata = resource == null ? null : resource.getMetadata();
      if (metadata == null || !namespace.equals(metadata.getNamespace())) {
        throw new IOException("Kubernetes resource namespace is inconsistent");
      }
      return new ResourceIdentity(resource.getApiVersion(), resource.getPlural(),
          resource.getKind(), metadata.getName(), metadata.getUid());
    }
  }
}
