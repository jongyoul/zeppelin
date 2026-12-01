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
package org.apache.zeppelin.interpreter.recovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable, append-only recovery ledger. A fully synced data object is itself recovery-critical;
 * the separate commit marker only records that the admission call completed. Consequently a crash
 * before the marker cannot erase the provider locator, and save never depends on rename or delete.
 */
final class VersionedRecoveryLedger {
  private static final Pattern ENTRY = Pattern.compile(
      "^([A-Za-z0-9_-]+)\\.recovery\\.([0-9]{20})\\."
          + "([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})"
          + "\\.(data|commit)$");
  private static final Pattern ATOMIC_TEMP =
      Pattern.compile("^(.+\\.(?:data|commit))[0-9]+\\.tmp$");
  private static final String MARKER_VERSION = "recovery-commit-v1";

  interface Store {
    List<String> list() throws IOException;

    void writeExclusive(String name, String content) throws IOException;

    String read(String name) throws IOException;

    void delete(String name) throws IOException;
  }

  static final class Snapshot {
    private final String settingName;
    private final long generation;
    private final String content;

    Snapshot(String settingName, long generation, String content) {
      this.settingName = settingName;
      this.generation = generation;
      this.content = content;
    }

    String getSettingName() {
      return settingName;
    }

    long getGeneration() {
      return generation;
    }

    String getContent() {
      return content;
    }
  }

  private final Store store;
  private final String writerId;

  VersionedRecoveryLedger(Store store) {
    this(store, UUID.randomUUID().toString());
  }

  VersionedRecoveryLedger(Store store, String writerId) {
    if (writerId == null
        || !writerId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
      throw new IllegalArgumentException("Recovery ledger writer identity is invalid");
    }
    this.store = store;
    this.writerId = writerId;
  }

  static boolean isCommittedEntryName(String name) {
    return name != null && ENTRY.matcher(name).matches();
  }

  /** Returns the exact committed destination encoded by FileUtils.createTempFile, if any. */
  static java.util.Optional<String> atomicTempDestinationName(String name) {
    if (name == null) {
      return java.util.Optional.empty();
    }
    Matcher matcher = ATOMIC_TEMP.matcher(name);
    if (!matcher.matches() || !isCommittedEntryName(matcher.group(1))) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(matcher.group(1));
  }

  synchronized long commit(String settingName, String content) throws IOException {
    if (settingName == null || settingName.isEmpty() || content == null) {
      throw new IOException("Recovery ledger entry is invalid");
    }
    List<Entry> entries = parseEntries(store.list());
    long generation = 1;
    for (Entry entry : entries) {
      if (settingName.equals(entry.settingName)) {
        if (!writerId.equals(entry.writerId)) {
          throw new IOException(
              "Recovery ledger is already owned by another live server writer");
        }
        if (entry.generation == Long.MAX_VALUE) {
          throw new IOException("Recovery ledger generation is exhausted");
        }
        generation = Math.max(generation, entry.generation + 1);
      }
    }

    String encodedSetting = encodedSetting(settingName);
    if (encodedSetting.length() > 1024) {
      throw new IOException("Interpreter setting name is too long for recovery storage");
    }
    String prefix = encodedSetting + ".recovery."
        + String.format("%020d", generation) + "." + writerId;
    String dataName = prefix + ".data";
    store.writeExclusive(dataName, content);
    if (!content.equals(store.read(dataName))) {
      throw new IOException("Recovery ledger data verification failed");
    }
    String marker = MARKER_VERSION + "\n" + dataName + "\n" + digest(content) + "\n";
    String markerName = prefix + ".commit";
    store.writeExclusive(markerName, marker);
    if (!marker.equals(store.read(markerName))) {
      throw new IOException("Recovery ledger commit verification failed");
    }
    for (Entry entry : parseEntries(store.list())) {
      if (settingName.equals(entry.settingName) && entry.generation == generation
          && !writerId.equals(entry.writerId)) {
        // Preserve both data objects. Each may be the only durable locator for a provider
        // incarnation created by its writer, so silently selecting or deleting either one is
        // unsafe. Coordinated restart reconciliation must resolve the conflict.
        throw new IOException("Concurrent recovery ledger writers used the same generation");
      }
    }

    // The new immutable generation is durable before any older object is removed.
    for (Entry entry : entries) {
      if (settingName.equals(entry.settingName) && entry.generation < generation) {
        store.delete(entry.name);
      }
    }
    return generation;
  }

  synchronized List<Snapshot> latest() throws IOException {
    List<Entry> entries = parseEntries(store.list());
    Map<String, Long> latestGenerations = new HashMap<>();
    for (Entry entry : entries) {
      latestGenerations.merge(entry.settingName, entry.generation, Math::max);
    }
    List<Snapshot> snapshots = new ArrayList<>();
    for (Map.Entry<String, Long> latest : latestGenerations.entrySet()) {
      List<Entry> generationEntries = new ArrayList<>();
      for (Entry entry : entries) {
        if (entry.settingName.equals(latest.getKey())
            && entry.generation == latest.getValue()) {
          generationEntries.add(entry);
        }
      }
      snapshots.add(resolve(latest.getKey(), latest.getValue(), generationEntries));
    }
    snapshots.sort((left, right) -> left.settingName.compareTo(right.settingName));
    return snapshots;
  }

  synchronized void deleteAll(String settingName) throws IOException {
    List<Entry> entries = parseEntries(store.list());
    // Remove markers first. A cleanup crash then leaves data that remains independently
    // recoverable, never a marker that points at an already deleted provider record.
    entries.sort((left, right) -> Boolean.compare(left.data, right.data));
    for (Entry entry : entries) {
      if (settingName.equals(entry.settingName)) {
        store.delete(entry.name);
      }
    }
  }

  private Snapshot resolve(String settingName, long generation, List<Entry> entries)
      throws IOException {
    Map<String, String> data = new HashMap<>();
    List<Entry> markers = new ArrayList<>();
    Set<String> writerIds = new HashSet<>();
    for (Entry entry : entries) {
      writerIds.add(entry.writerId);
      if (entry.data) {
        data.put(entry.name, store.read(entry.name));
      } else {
        markers.add(entry);
      }
    }
    if (data.isEmpty()) {
      throw new IOException("Recovery commit has no durable data object");
    }
    if (writerIds.size() != 1) {
      throw new IOException("Recovery generation contains concurrent server writers");
    }
    String selected = null;
    for (String content : data.values()) {
      if (selected != null && !selected.equals(content)) {
        throw new IOException("Recovery generation contains conflicting data objects");
      }
      selected = content;
    }
    for (Entry marker : markers) {
      String[] lines = store.read(marker.name).split("\\n", -1);
      if (lines.length != 4 || !MARKER_VERSION.equals(lines[0]) || !lines[3].isEmpty()
          || !data.containsKey(lines[1]) || !digest(data.get(lines[1])).equals(lines[2])) {
        throw new IOException("Recovery commit marker is invalid");
      }
    }
    return new Snapshot(settingName, generation, selected);
  }

  private static List<Entry> parseEntries(List<String> names) throws IOException {
    if (names == null) {
      throw new IOException("Unable to enumerate recovery ledger");
    }
    if (names.size() > 4096) {
      throw new IOException("Recovery ledger contains too many objects");
    }
    List<Entry> entries = new ArrayList<>();
    for (String name : names) {
      if (name == null || name.length() > 2048) {
        throw new IOException("Recovery ledger filename is invalid");
      }
      Matcher matcher = ENTRY.matcher(name);
      if (!matcher.matches()) {
        throw new IOException(
            "Unsupported recovery metadata requires a coordinated restart");
      }
      String settingName;
      long generation;
      try {
        settingName = new String(Base64.getUrlDecoder().decode(matcher.group(1)),
            StandardCharsets.UTF_8);
        generation = Long.parseLong(matcher.group(2));
      } catch (IllegalArgumentException e) {
        throw new IOException("Recovery ledger filename is invalid", e);
      }
      if (settingName.isEmpty() || generation <= 0) {
        throw new IOException("Recovery ledger filename is invalid");
      }
      entries.add(new Entry(name, settingName, generation, matcher.group(3),
          "data".equals(matcher.group(4))));
    }
    return entries;
  }

  private static String encodedSetting(String settingName) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(
        settingName.getBytes(StandardCharsets.UTF_8));
  }

  private static String digest(String content) throws IOException {
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(
          MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is unavailable", e);
    }
  }

  private static final class Entry {
    private final String name;
    private final String settingName;
    private final long generation;
    private final String writerId;
    private final boolean data;

    private Entry(String name,
                  String settingName,
                  long generation,
                  String writerId,
                  boolean data) {
      this.name = name;
      this.settingName = settingName;
      this.generation = generation;
      this.writerId = writerId;
      this.data = data;
    }
  }
}
