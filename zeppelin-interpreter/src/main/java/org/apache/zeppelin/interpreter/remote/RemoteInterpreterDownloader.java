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

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.interpreter.thrift.LibraryMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RemoteInterpreterDownloader {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterDownloader.class);

  private static final int MAX_LIBRARY_DOWNLOAD_ATTEMPTS = 3;

  private final RemoteInterpreterEventClient client;
  private final String interpreter;
  private final File localRepoDir;

  public RemoteInterpreterDownloader(
      String interpreter,
      RemoteInterpreterEventClient client,
      File localRepoDir) {
    this.client = client;
    this.interpreter = interpreter;
    this.localRepoDir = localRepoDir;
  }

  public static void main(String[] args) {
    if (args.length == 4) {
      String zeppelinServerHost = args[0];
      int port = Integer.parseInt(args[1]);
      String interpreter = args[2];
      String localRepoPath = args[3];
      String interpreterGroupId = System.getenv("INTERPRETER_GROUP_ID");
      String callbackToken = null;
      try {
        callbackToken = loadCallbackCredential(System.getenv());
      } catch (IOException e) {
        LOGGER.error("Interpreter library synchronization credentials are invalid", e);
        System.exit(74);
      }
      if (StringUtils.isAnyBlank(interpreterGroupId, callbackToken)) {
        LOGGER.error("Interpreter library synchronization credentials are unavailable");
        System.exit(78);
      }
      try (RemoteInterpreterEventClient intpEventClient = new RemoteInterpreterEventClient(
          zeppelinServerHost, port, 3, interpreterGroupId, callbackToken)) {
        RemoteInterpreterDownloader downloader = new RemoteInterpreterDownloader(interpreter,
            intpEventClient, new File(localRepoPath));
        downloader.syncAllLibraries();
      } catch (RuntimeException | IOException e) {
        LOGGER.error("Interpreter library synchronization failed", e);
        System.exit(74);
      }
    } else {
      LOGGER.error(
          "Wrong amount of Arguments. Expected: [ZeppelinHostname] [ZeppelinPort] [InterpreterName] [LocalRepoPath]");
      // based on sysexits.h, 64 indicated a command line usage error
      System.exit(64);
    }
  }

  static String loadCallbackCredential(Map<String, String> environment) throws IOException {
    String token = environment.get(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    if (StringUtils.isNotBlank(token)) {
      return token;
    }
    String credentialPath = environment.get(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV);
    if (StringUtils.isBlank(credentialPath)) {
      return null;
    }
    Path credentialFile = Path.of(credentialPath).toAbsolutePath().normalize();
    if (!Files.isRegularFile(credentialFile, LinkOption.NOFOLLOW_LINKS)
        || Files.size(credentialFile) > 256) {
      throw new IOException("Interpreter credential file is unavailable or invalid");
    }
    RemoteInterpreterServer.verifyOwnerOnlyCredentialFile(credentialFile);
    List<String> lines = Files.readAllLines(credentialFile, StandardCharsets.UTF_8);
    if (lines.size() != 2 || !lines.get(0).matches("[A-Za-z0-9_-]{43}")
        || !lines.get(1).matches("[A-Za-z0-9_-]{43}")) {
      throw new IOException("Interpreter credential file contents are invalid");
    }
    return lines.get(0);
  }

  private void syncAllLibraries() throws IOException {
    LOGGER.info("Loading all libraries for interpreter {} to {}", interpreter, localRepoDir);
    List<LibraryMetadata> metadatas = client.getAllLibraryMetadatas(interpreter);
    if (!localRepoDir.isDirectory()) {
      throw new IOException(localRepoDir + " is not a directory");
    }
    Set<String> syncedLibraries = new HashSet<>();
    // Add or update new libraries
    for (LibraryMetadata metadata : metadatas) {
      File library = new File(localRepoDir, metadata.getName());
      addOrUpdateLibrary(library, metadata);
      syncedLibraries.add(metadata.getName());
    }
    // Delete old Jar files
    for (File file : FileUtils.listFiles(localRepoDir, new String[] { "jar" }, false)) {
      if (!syncedLibraries.contains(file.getName())) {
        LOGGER.info("Delete {}, because it's not present on the server side", file.toPath());
        Files.delete(file.toPath());
      }
    }
  }

  private void addOrUpdateLibrary(File library, LibraryMetadata metadata) throws IOException {
    if (library.exists() && library.canRead()) {
      long localChecksum = FileUtils.checksumCRC32(library);
      if (localChecksum == metadata.getChecksum()) {
        LOGGER.info("Library {} is present ", library.getName());
      } else {
        Files.delete(library.toPath());
        downloadLibrary(library, metadata);
      }
    } else {
      downloadLibrary(library, metadata);
    }
  }

  private void downloadLibrary(File library, LibraryMetadata metadata) throws IOException {
    LOGGER.debug("Trying to download library {} to {}", metadata.getName(), library);
    if (!library.createNewFile()) {
      throw new IOException("Unable to create library file " + library);
    }
    int attempt = 0;
    while (attempt < MAX_LIBRARY_DOWNLOAD_ATTEMPTS) {
      ByteBuffer bytes = client.getLibrary(interpreter, metadata.getName());
      if (bytes == null) {
        LOGGER.error("Library {} returned no bytes. Attempt {} of {}",
            metadata.getName(), ++attempt, MAX_LIBRARY_DOWNLOAD_ATTEMPTS);
      } else {
        FileUtils.writeByteArrayToFile(library, bytes.array());
        if (FileUtils.checksumCRC32(library) == metadata.getChecksum()) {
          LOGGER.info("Library {} successfully transferred", library.getName());
          return;
        }
        LOGGER.error("Library checksum did not match. Attempt {} of {}", ++attempt,
            MAX_LIBRARY_DOWNLOAD_ATTEMPTS);
      }
    }
    Files.deleteIfExists(library.toPath());
    throw new IOException("Unable to download verified library " + metadata.getName());
  }
}
