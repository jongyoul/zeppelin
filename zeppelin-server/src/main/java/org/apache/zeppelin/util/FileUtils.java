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

package org.apache.zeppelin.util;

import org.apache.commons.io.IOUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public class FileUtils {

  private FileUtils() {
    throw new IllegalStateException("Utility class");
  }

  public static void atomicWriteToFile(String content, File file, Set<PosixFilePermission> permissions) throws IOException {
    FileSystem defaultFileSystem = FileSystems.getDefault();
    Path destinationFilePath = defaultFileSystem.getPath(file.getCanonicalPath());
    Path destinationDirectory = destinationFilePath.getParent();
    Files.createDirectories(destinationDirectory);
    File tempFile = Files.createTempFile(destinationDirectory, file.getName(), null).toFile();
    if (permissions != null && !permissions.isEmpty()) {
      setOwnerOnlyPermissions(tempFile.toPath(), permissions);
    }
    try (FileOutputStream out = new FileOutputStream(tempFile)) {
      IOUtils.write(content, out, StandardCharsets.UTF_8);
    } catch (IOException iox) {
      if (!tempFile.delete()) {
        tempFile.deleteOnExit();
      }
      throw iox;
    }
    try {
      file.getParentFile().mkdirs();
      // A plain replace is not atomic, so two writers moving their own temp file onto the
      // same destination can make one of them fail with NoSuchFileException and leave its
      // temp file behind. The temp file is created in the destination directory, so this
      // move never crosses file systems and the atomic move is always supported.
      Files.move(tempFile.toPath(), destinationFilePath,
              StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      if (permissions != null && !permissions.isEmpty()) {
        setOwnerOnlyPermissions(destinationFilePath, permissions);
        verifyOwnerOnlyPermissions(destinationFilePath, permissions);
      }
    } catch (IOException iox) {
      if (!tempFile.delete()) {
        tempFile.deleteOnExit();
      }
      throw iox;
    }
  }

  private static void setOwnerOnlyPermissions(Path path, Set<PosixFilePermission> permissions)
      throws IOException {
    PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
    if (posix != null) {
      Files.setPosixFilePermissions(path, permissions);
      return;
    }
    AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
    if (acl == null) {
      throw new IOException("File system cannot enforce owner-only permissions: " + path);
    }
    UserPrincipal owner = Files.getOwner(path);
    AclEntry entry = AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.of(
            AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.READ_ACL,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.SYNCHRONIZE))
        .build();
    acl.setAcl(Collections.singletonList(entry));
  }

  public static Path createOwnerOnlyTempDirectory(Path parent, String prefix) throws IOException {
    Files.createDirectories(parent);
    Path directory = Files.createTempDirectory(parent, prefix);
    try {
      verifyCurrentOwner(directory);
      PosixFileAttributeView posix = Files.getFileAttributeView(
          directory, PosixFileAttributeView.class);
      if (posix != null) {
        Set<PosixFilePermission> permissions = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(directory, permissions);
        if (!Files.getPosixFilePermissions(directory).equals(permissions)) {
          throw new IOException(
              "Owner-only directory permissions were not preserved: " + directory);
        }
        return directory;
      }
      AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
      if (acl == null) {
        throw new IOException("File system cannot enforce an owner-only directory: " + directory);
      }
      UserPrincipal owner = Files.getOwner(directory);
      AclEntry entry = AclEntry.newBuilder()
          .setType(AclEntryType.ALLOW)
          .setPrincipal(owner)
          .setPermissions(EnumSet.of(
              AclEntryPermission.READ_DATA,
              AclEntryPermission.WRITE_DATA,
              AclEntryPermission.APPEND_DATA,
              AclEntryPermission.EXECUTE,
              AclEntryPermission.DELETE_CHILD,
              AclEntryPermission.READ_ATTRIBUTES,
              AclEntryPermission.WRITE_ATTRIBUTES,
              AclEntryPermission.READ_ACL,
              AclEntryPermission.WRITE_ACL,
              AclEntryPermission.DELETE,
              AclEntryPermission.SYNCHRONIZE))
          .build();
      acl.setAcl(Collections.singletonList(entry));
      if (acl.getAcl().isEmpty()
          || acl.getAcl().stream().anyMatch(candidate -> !candidate.principal().equals(owner))) {
        throw new IOException("Owner-only directory ACL was not preserved: " + directory);
      }
      return directory;
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(directory);
      } catch (IOException cleanupFailure) {
        e.addSuppressed(cleanupFailure);
      }
      throw e;
    }
  }

  /** Creates or tightens a configured directory so only its owner can traverse or mutate it. */
  public static void ensureOwnerOnlyDirectory(Path directory) throws IOException {
    if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
        && (Files.isSymbolicLink(directory)
            || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))) {
      throw new IOException("Owner-only directory path is not a real directory: " + directory);
    }
    Files.createDirectories(directory);
    verifyCurrentOwner(directory);
    PosixFileAttributeView posix = Files.getFileAttributeView(
        directory, PosixFileAttributeView.class);
    if (posix != null) {
      Set<PosixFilePermission> permissions = EnumSet.of(
          PosixFilePermission.OWNER_READ,
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.OWNER_EXECUTE);
      Files.setPosixFilePermissions(directory, permissions);
      verifyOwnerOnlyPermissions(directory, permissions);
      return;
    }
    AclFileAttributeView acl = Files.getFileAttributeView(directory, AclFileAttributeView.class);
    if (acl == null) {
      throw new IOException("File system cannot enforce an owner-only directory: " + directory);
    }
    UserPrincipal owner = Files.getOwner(directory);
    AclEntry entry = AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.of(
            AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.EXECUTE,
            AclEntryPermission.DELETE_CHILD,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.READ_ACL,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.DELETE,
            AclEntryPermission.SYNCHRONIZE))
        .build();
    acl.setAcl(Collections.singletonList(entry));
    verifyOwnerOnlyPermissions(directory, Collections.emptySet());
  }

  /** Verifies an existing regular file without following links or weakening its permissions. */
  public static void verifyOwnerOnlyFile(Path file,
                                         Set<PosixFilePermission> permissions)
      throws IOException {
    if (file == null || permissions == null || permissions.isEmpty()
        || Files.isSymbolicLink(file)
        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Owner-only file path is not a real regular file: " + file);
    }
    verifyCurrentOwner(file);
    verifyOwnerOnlyPermissions(file, permissions);
  }

  private static void verifyCurrentOwner(Path path) throws IOException {
    String userName = System.getProperty("user.name");
    if (userName == null || userName.isBlank()) {
      throw new IOException("Current filesystem owner is unavailable");
    }
    UserPrincipal current = path.getFileSystem().getUserPrincipalLookupService()
        .lookupPrincipalByName(userName);
    if (!Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(current)) {
      throw new IOException("Filesystem object is not owned by the current user: " + path);
    }
  }

  private static void verifyOwnerOnlyPermissions(Path path,
                                                 Set<PosixFilePermission> permissions)
      throws IOException {
    PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
    if (posix != null) {
      if (!Files.getPosixFilePermissions(path).equals(permissions)) {
        throw new IOException("Owner-only permissions were not preserved: " + path);
      }
      return;
    }
    AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
    UserPrincipal owner = Files.getOwner(path);
    if (acl == null || acl.getAcl().isEmpty()
        || acl.getAcl().stream().anyMatch(entry -> !entry.principal().equals(owner))) {
      throw new IOException("Owner-only ACL was not preserved: " + path);
    }
  }

  public static void atomicWriteToFile(String content, File file) throws IOException {
    atomicWriteToFile(content, file, null);
  }

  public static String readFromFile(File file) throws IOException {
    try (FileInputStream is = new FileInputStream(file)) {
      return IOUtils.toString(is, StandardCharsets.UTF_8);
    }
  }
}
