// Copyright 2019 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.remote;

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.Directory;
import build.bazel.remote.execution.v2.DirectoryNode;
import build.bazel.remote.execution.v2.FileNode;
import build.bazel.remote.execution.v2.SymlinkNode;
import build.bazel.remote.execution.v2.Tree;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.common.hash.HashCode;
import com.google.devtools.build.lib.actions.ActionInput;
import com.google.devtools.build.lib.actions.ActionInputHelper;
import com.google.devtools.build.lib.actions.ActionInputMap;
import com.google.devtools.build.lib.actions.ActionInputPrefetcher.Priority;
import com.google.devtools.build.lib.actions.ActionInputPrefetcher.Reason;
import com.google.devtools.build.lib.actions.ActionOutputDirectoryHelper;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.actions.Artifact.TreeArtifact;
import com.google.devtools.build.lib.actions.Artifact.TreeFileArtifact;
import com.google.devtools.build.lib.actions.FileArtifactValue;
import com.google.devtools.build.lib.actions.FileContentsProxy;
import com.google.devtools.build.lib.actions.FileStatusWithMetadata;
import com.google.devtools.build.lib.actions.StaticInputMetadataProvider;
import com.google.devtools.build.lib.actions.VirtualActionInput;
import com.google.devtools.build.lib.actions.util.ActionsTestUtil;
import com.google.devtools.build.lib.cmdline.RepositoryName;
import com.google.devtools.build.lib.events.EventBusEventHandler;
import com.google.devtools.build.lib.events.EventKind;
import com.google.devtools.build.lib.events.Reporter;
import com.google.devtools.build.lib.events.StoredEventHandler;
import com.google.devtools.build.lib.remote.common.BulkTransferException;
import com.google.devtools.build.lib.remote.common.OutputDigestMismatchException;
import com.google.devtools.build.lib.remote.options.RemoteOutputsMode;
import com.google.devtools.build.lib.remote.util.DigestUtil;
import com.google.devtools.build.lib.remote.util.InMemoryCacheClient;
import com.google.devtools.build.lib.testutil.TestThread;
import com.google.devtools.build.lib.testutil.TestUtils;
import com.google.devtools.build.lib.util.OS;
import com.google.devtools.build.lib.util.Pair;
import com.google.devtools.build.lib.util.TempPathGenerator;
import com.google.devtools.build.lib.vfs.DigestHashFunction;
import com.google.devtools.build.lib.vfs.FileSystem;
import com.google.devtools.build.lib.vfs.FileSystemUtils;
import com.google.devtools.build.lib.vfs.JavaIoFileSystem;
import com.google.devtools.build.lib.vfs.OutputPermissions;
import com.google.devtools.build.lib.vfs.Path;
import com.google.devtools.build.lib.vfs.PathFragment;
import com.google.devtools.build.lib.vfs.SymlinkTargetType;
import com.google.devtools.build.lib.vfs.SyscallCache;
import com.google.devtools.build.lib.vfs.inmemoryfs.InMemoryFileSystem;
import com.google.devtools.build.skyframe.SkyFunction;
import io.grpc.Status;
import java.io.FileNotFoundException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import javax.annotation.Nullable;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link RemoteActionInputFetcher}. */
@RunWith(JUnit4.class)
public class RemoteActionInputFetcherTest extends ActionInputPrefetcherTestBase {
  private static final RemoteOutputChecker DUMMY_REMOTE_OUTPUT_CHECKER =
      new RemoteOutputChecker("build", RemoteOutputsMode.MINIMAL, ImmutableList.of());

  private DigestUtil digestUtil;

  @Override
  public void setUp() throws IOException {
    super.setUp();
    Path dev = fs.getPath("/dev");
    dev.createDirectory();
    dev.setWritable(false);
    digestUtil = new DigestUtil(SyscallCache.NO_CACHE, HASH_FUNCTION);
  }

  @Override
  protected AbstractActionInputPrefetcher createPrefetcher(Map<HashCode, byte[]> cas) {
    CombinedCache combinedCache = newCombinedCache(digestUtil, cas);
    return new RemoteActionInputFetcher(
        new Reporter(new EventBusEventHandler(eventBus)),
        "none",
        "none",
        combinedCache,
        execRoot,
        tempPathGenerator,
        DUMMY_REMOTE_OUTPUT_CHECKER,
        ActionOutputDirectoryHelper.createForTesting(),
        OutputPermissions.READONLY);
  }

  @Test
  public void testStagingVirtualActionInput() throws Exception {
    // arrange
    CombinedCache combinedCache = newCombinedCache(digestUtil, new HashMap<>());
    RemoteActionInputFetcher actionInputFetcher =
        new RemoteActionInputFetcher(
            new Reporter(EventBusEventHandler.createWithNewEventBus()),
            "none",
            "none",
            combinedCache,
            execRoot,
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);
    VirtualActionInput a = ActionsTestUtil.createVirtualActionInput("file1", "hello world");

    // act
    wait(
        actionInputFetcher.prefetchFilesInterruptibly(
            action,
            ImmutableList.of(a),
            (ActionInput unused) -> null,
            Priority.MEDIUM,
            Reason.INPUTS));

    // assert
    Path p = execRoot.getRelative(a.getExecPath());
    assertThat(FileSystemUtils.readContent(p, StandardCharsets.UTF_8)).isEqualTo("hello world");
    assertThat(p.isExecutable()).isTrue();
    assertThat(actionInputFetcher.downloadedFiles()).isEmpty();
    assertThat(actionInputFetcher.downloadsInProgress()).isEmpty();
  }

  @Test
  public void testStagingEmptyVirtualActionInput() throws Exception {
    // arrange
    CombinedCache combinedCache = newCombinedCache(digestUtil, new HashMap<>());
    RemoteActionInputFetcher actionInputFetcher =
        new RemoteActionInputFetcher(
            new Reporter(EventBusEventHandler.createWithNewEventBus()),
            "none",
            "none",
            combinedCache,
            execRoot,
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);

    // act
    wait(
        actionInputFetcher.prefetchFilesInterruptibly(
            action,
            ImmutableList.of(VirtualActionInput.EMPTY_MARKER),
            (ActionInput unused) -> null,
            Priority.MEDIUM,
            Reason.INPUTS));

    // assert that nothing happened
    assertThat(actionInputFetcher.downloadedFiles()).isEmpty();
    assertThat(actionInputFetcher.downloadsInProgress()).isEmpty();
  }

  @Test
  public void prefetchFiles_missingFiles_failsWithSpecificMessage() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ new HashMap<>());
    AbstractActionInputPrefetcher prefetcher = createPrefetcher(new HashMap<>());

    var error =
        assertThrows(
            BulkTransferException.class,
            () ->
                wait(
                    prefetcher.prefetchFilesInterruptibly(
                        action,
                        ImmutableList.of(a),
                        metadata::get,
                        Priority.MEDIUM,
                        Reason.INPUTS)));

    assertThat(prefetcher.downloadedFiles()).isEmpty();
    assertThat(prefetcher.downloadsInProgress()).isEmpty();
    var m = metadata.get(a);
    var digest = DigestUtil.buildDigest(m.getDigest(), m.getSize());
    assertThat(error)
        .hasMessageThat()
        .contains(String.format("%s/%s", digest.getHash(), digest.getSizeBytes()));
  }

  @Test
  public void prefetchFiles_unavailableCache_reportsLostInputsAndCauseOnce() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ null);
    Artifact b = createRemoteArtifact("file2", "goodbye world", metadata, /* cas= */ null);
    var events = new StoredEventHandler();

    var error =
        prefetchWithDownloadFailure(
            metadata,
            events,
            new IOException(
                Status.UNAVAILABLE.withDescription("connection lost").asRuntimeException()));

    assertThat(error.getLostArtifacts(inputResolver(metadata)).byDigest().values())
        .containsExactly(a, b);
    assertThat(error).hasMessageThat().contains("UNAVAILABLE: connection lost");
    assertThat(events.getEvents()).hasSize(1);
    assertThat(events.getEvents().getFirst().getKind()).isEqualTo(EventKind.WARNING);
    assertThat(events.getEvents().getFirst().getMessage())
        .contains("Remote Cache: UNAVAILABLE: connection lost");
  }

  @Test
  public void prefetchFiles_unreachableHttpCache_reportsLostInputs() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ null);

    for (IOException failure :
        ImmutableList.of(
            new ConnectException("Connection refused"),
            new NoRouteToHostException("No route to host"),
            new UnknownHostException("cache.example.com"),
            new SSLHandshakeException("Remote host terminated the handshake"))) {
      var error = prefetchWithDownloadFailure(metadata, new StoredEventHandler(), failure);

      assertWithMessage(failure.toString())
          .that(error.getLostArtifacts(inputResolver(metadata)).byDigest().values())
          .containsExactly(a);
    }
  }

  @Test
  public void prefetchFiles_corruptedBlob_reportsLostInputs() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ null);

    var error =
        prefetchWithDownloadFailure(
            metadata,
            new StoredEventHandler(),
            new OutputDigestMismatchException(
                digestUtil.computeAsUtf8("hello world"), digestUtil.computeAsUtf8("other")));

    assertThat(error.getLostArtifacts(inputResolver(metadata)).byDigest().values())
        .containsExactly(a);
  }

  @Test
  public void prefetchFiles_corruptedBlobs_warnsOnce() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, cas);
    Artifact b = createRemoteArtifact("file2", "goodbye world", metadata, cas);
    var failures = new HashMap<Digest, IOException>();
    for (var m : metadata.values()) {
      Digest digest = DigestUtil.buildDigest(m.getDigest(), m.getSize());
      failures.put(
          digest, new OutputDigestMismatchException(digest, digestUtil.computeAsUtf8("other")));
    }
    var events = new StoredEventHandler();

    var error = prefetchWithDownloadFailures(metadata, events, failures);

    assertThat(error.getLostArtifacts(inputResolver(metadata)).byDigest().values())
        .containsExactly(a, b);
    assertThat(events.getEvents()).hasSize(1);
  }

  @Test
  public void prefetchFiles_expiredDeadlines_warnsOnce() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    var unused1 = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ null);
    var unused2 = createRemoteArtifact("file2", "goodbye world", metadata, /* cas= */ null);
    var failures = new HashMap<Digest, IOException>();
    for (var m : metadata.values()) {
      failures.put(
          DigestUtil.buildDigest(m.getDigest(), m.getSize()),
          new IOException(
              Status.DEADLINE_EXCEEDED
                  .withDescription("deadline exceeded after 59.%ds".formatted(m.getSize()))
                  .asRuntimeException()));
    }
    var events = new StoredEventHandler();

    var unused = prefetchWithDownloadFailures(metadata, events, failures);

    assertThat(events.getEvents()).hasSize(1);
  }

  @Test
  public void prefetchFiles_permissionDenied_keepsError() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    var unused = createRemoteArtifact("file1", "hello world", metadata, /* cas= */ null);
    var events = new StoredEventHandler();
    var failure = new IOException(Status.PERMISSION_DENIED.asRuntimeException());

    var error = prefetchWithDownloadFailure(metadata, events, failure);

    assertThat(error.getSuppressed()).asList().containsExactly(failure);
    assertThat(error.getLostArtifacts(inputResolver(metadata)).isEmpty()).isTrue();
    assertThat(events.getEvents()).isEmpty();
  }

  @Test
  public void prefetchFiles_localDiskFull_keepsError() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact a = createRemoteArtifact("file1", "hello world", metadata, cas);
    AbstractActionInputPrefetcher prefetcher = createPrefetcher(cas);
    var failure = new IOException("No space left on device");
    doAnswer(
            invocation ->
                new OutputStream() {
                  @Override
                  public void write(int b) throws IOException {
                    throw failure;
                  }
                })
        .when(fs)
        .getOutputStream(any(), anyBoolean(), anyBoolean());

    var error =
        assertThrows(
            BulkTransferException.class,
            () ->
                wait(
                    prefetcher.prefetchFilesInterruptibly(
                        action,
                        ImmutableList.of(a),
                        metadata::get,
                        Priority.MEDIUM,
                        Reason.INPUTS)));

    assertThat(error.getSuppressed()).asList().containsExactly(failure);
    assertThat(error.getLostArtifacts(inputResolver(metadata)).isEmpty()).isTrue();
  }

  @Test
  public void createSymbolicLink_whileTargetIsMovedIntoPlace_waitsForMove() throws Exception {
    assertSymlinkWaitsForPrefetchOfItsTarget("file", /* resolvedPath= */ null);
  }

  @Test
  public void createSymbolicLink_targetBelowSymlinkToDirectory_waitsForMove() throws Exception {
    Path outputRoot = artifactRoot.getRoot().asPath();
    outputRoot.getChild("dirlink").createSymbolicLink(outputRoot);

    assertSymlinkWaitsForPrefetchOfItsTarget("dirlink/file", /* resolvedPath= */ null);
  }

  @Test
  public void createSymbolicLink_whileTargetIsReplacedByCopy_waitsForCopy() throws Exception {
    assertSymlinkWaitsForPrefetchOfItsTarget(
        "file", artifactRoot.getRoot().asPath().getChild("target").asFragment());
  }

  @Test
  public void prefetchFiles_whileSymlinkInChainIsReplacedByCopy_waitsForCopy() throws Exception {
    byte[] contents = "contents".getBytes(StandardCharsets.UTF_8);
    var digest = digestUtil.compute(contents);
    var cache =
        newCombinedCache(
            digestUtil, Map.of(HashCode.fromBytes(DigestUtil.toBinaryDigest(digest)), contents));
    var externalDir = PathFragment.create("/output_base/external");
    var overlayFs = new RemoteExternalOverlayFileSystem(externalDir, fs);
    var reporter = new Reporter(new EventBusEventHandler(eventBus));
    var prefetcher =
        new RemoteActionInputFetcher(
            reporter,
            "none",
            "none",
            cache,
            overlayFs.getPath(execRoot.asFragment()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);
    emulateFileSystemWithoutNativeSymlinks();
    // The repo contains the chain of symlinks link -> dir/link -> file.
    var dir =
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("link").setTarget("../file"))
            .build();
    var tree =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addFiles(FileNode.newBuilder().setName("file").setDigest(digest))
                    .addDirectories(
                        DirectoryNode.newBuilder()
                            .setName("dir")
                            .setDigest(digestUtil.compute(dir)))
                    .addSymlinks(SymlinkNode.newBuilder().setName("link").setTarget("dir/link")))
            .addChildren(dir)
            .build();
    var link = externalDir.getRelative("repo/link");
    var linkInDir = externalDir.getRelative("repo/dir/link");
    // Materializing the directory for another action replaces dir/link even if it exists already.
    // Do what it does on this thread instead of on one of the materialization executor, so that the
    // test can tell when it waits for a lock.
    var materializingThread =
        new TestThread(
            () -> {
              var metadata =
                  ((FileStatusWithMetadata) overlayFs.getPath(linkInDir).stat()).getMetadata();
              prefetcher.invalidateDownloads(ImmutableList.of(linkInDir));
              wait(
                  prefetcher.prefetchFilesInterruptibly(
                      action,
                      ImmutableList.of(ActionInputHelper.fromPath(linkInDir)),
                      unused -> metadata,
                      Priority.MEDIUM,
                      Reason.INPUTS));
            });
    // On Windows, a file can't be opened by others while it is being written. The writer keeps its
    // handle open until the prefetch has tried to open dir/link.
    var openAttempt = new ReentrantReadWriteLock();
    var handleOpen = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (materializingThread.getState() != Thread.State.NEW) {
                return invocation.callRealMethod();
              }
              openAttempt.writeLock().lock();
              try {
                materializingThread.start();
                awaitFinishedOrWaitingForLock(materializingThread);
                if (handleOpen.get()) {
                  throw new FileNotFoundException(
                      linkInDir
                          + " (The process cannot access the file because it is being used by"
                          + " another process)");
                }
                return invocation.callRealMethod();
              } finally {
                openAttempt.writeLock().unlock();
              }
            })
        .when(fs)
        .getInputStream(linkInDir);
    doAnswer(
            invocation -> {
              var out = (OutputStream) invocation.callRealMethod();
              if (materializingThread.isAlive()) {
                handleOpen.set(true);
                openAttempt.readLock().lock();
                openAttempt.readLock().unlock();
                handleOpen.set(false);
              }
              return out;
            })
        .when(fs)
        .getOutputStream(eq(linkInDir), anyBoolean(), anyBoolean());
    overlayFs.beforeCommand(
        cache, prefetcher, reporter, "none", "none", () -> null, Duration.ofHours(1));
    try {
      assertThat(
              overlayFs.injectRemoteRepo(
                  RepositoryName.create("repo"),
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  mock(SkyFunction.Environment.class)))
          .isTrue();
      var metadata = ((FileStatusWithMetadata) overlayFs.getPath(link).stat()).getMetadata();

      wait(
          prefetcher.prefetchFilesInterruptibly(
              action,
              ImmutableList.of(ActionInputHelper.fromPath(link)),
              unused -> metadata,
              Priority.MEDIUM,
              Reason.INPUTS));

      materializingThread.joinAndAssertState(TestUtils.WAIT_TIMEOUT_MILLISECONDS);
      for (var path : ImmutableList.of(link, linkInDir)) {
        assertThat(FileSystemUtils.readContent(fs.getPath(path))).isEqualTo(contents);
      }
    } finally {
      overlayFs.afterCommand();
    }
  }

  /**
   * Creates a symlink to an input in one action while the input is being put in place for another
   * one, on a file system that copies the target of a symlink.
   *
   * @param target the path of the input below the output root, through which it is linked to
   * @param resolvedPath the path of the file that the input is a symlink to, if any
   */
  private void assertSymlinkWaitsForPrefetchOfItsTarget(
      String target, @Nullable PathFragment resolvedPath) throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact input = createRemoteArtifact("file", "hello world", resolvedPath, metadata, cas);
    PathFragment inputPath = input.getPath().asFragment();
    var prefetcher = (RemoteActionInputFetcher) createPrefetcher(cas);
    emulateFileSystemWithoutNativeSymlinks();
    if (resolvedPath != null) {
      // The action that creates the input doesn't wait for its target to be downloaded.
      input.getPath().createSymbolicLink(resolvedPath);
    }
    var actionFs =
        new RemoteActionFileSystem(
            fs,
            execRoot.asFragment(),
            artifactRoot.getExecPathString(),
            new ActionInputMap(0),
            prefetcher);
    Path outputRoot = artifactRoot.getRoot().asPath();
    actionFs.getPath(outputRoot.asFragment()).createDirectoryAndParents();
    Path link = outputRoot.getChild("link");
    PathFragment targetPath = outputRoot.getRelative(target).asFragment();
    var linkingThread =
        new TestThread(() -> actionFs.getPath(link.asFragment()).createSymbolicLink(targetPath));
    // On Windows, a file that is being renamed or copied is visible at its new path before the
    // handle used for that is closed, but can't be opened by others in between.
    var handleOpen = new AtomicBoolean();
    doAnswer(
            invocation -> {
              handleOpen.set(true);
              var result = invocation.callRealMethod();
              linkingThread.start();
              awaitFinishedOrWaitingForLock(linkingThread);
              handleOpen.set(false);
              return result;
            })
        .when(fs)
        .renameTo(any(), eq(inputPath));
    doAnswer(
            invocation -> {
              handleOpen.set(true);
              return new FilterOutputStream((OutputStream) invocation.callRealMethod()) {
                @Override
                public void close() throws IOException {
                  super.close();
                  linkingThread.start();
                  awaitFinishedOrWaitingForLock(linkingThread);
                  handleOpen.set(false);
                }
              };
            })
        .when(fs)
        .getOutputStream(eq(inputPath), anyBoolean(), anyBoolean());
    doAnswer(
            invocation -> {
              if (handleOpen.get()) {
                throw new FileNotFoundException(
                    targetPath
                        + " (The process cannot access the file because it is being used by"
                        + " another process)");
              }
              return invocation.callRealMethod();
            })
        .when(fs)
        .getInputStream(targetPath);

    wait(
        prefetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));

    linkingThread.joinAndAssertState(TestUtils.WAIT_TIMEOUT_MILLISECONDS);
    assertThat(link.isSymbolicLink()).isFalse();
    assertThat(FileSystemUtils.readContent(link, StandardCharsets.UTF_8)).isEqualTo("hello world");
  }

  /** Prefetches the given files from a cache that fails to download each of them. */
  private BulkTransferException prefetchWithDownloadFailure(
      Map<ActionInput, FileArtifactValue> metadata,
      StoredEventHandler events,
      IOException failure) {
    var failures = new HashMap<Digest, IOException>();
    for (var m : metadata.values()) {
      failures.put(DigestUtil.buildDigest(m.getDigest(), m.getSize()), failure);
    }
    return prefetchWithDownloadFailures(metadata, events, failures);
  }

  private BulkTransferException prefetchWithDownloadFailures(
      Map<ActionInput, FileArtifactValue> metadata,
      StoredEventHandler events,
      Map<Digest, IOException> failures) {
    var cacheClient = new InMemoryCacheClient();
    failures.forEach(cacheClient::addDownloadFailure);
    var prefetcher =
        new RemoteActionInputFetcher(
            new Reporter(events),
            "none",
            "none",
            newCombinedCache(digestUtil, cacheClient),
            execRoot,
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);
    return assertThrows(
        BulkTransferException.class,
        () ->
            wait(
                prefetcher.prefetchFilesInterruptibly(
                    action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS)));
  }

  private static Function<PathFragment, ActionInput> inputResolver(
      Map<ActionInput, FileArtifactValue> metadata) {
    return new StaticInputMetadataProvider(metadata)::getInput;
  }

  @Test
  public void prefetchFiles_remoteRepository_preservesExecutableBits() throws Exception {
    byte[] contents = "contents".getBytes(StandardCharsets.UTF_8);
    var digest = digestUtil.compute(contents);
    var cache =
        newCombinedCache(
            digestUtil, Map.of(HashCode.fromBytes(DigestUtil.toBinaryDigest(digest)), contents));
    var externalDir = PathFragment.create("/output_base/external");
    var overlayFs = new RemoteExternalOverlayFileSystem(externalDir, fs);
    var reporter = new Reporter(new EventBusEventHandler(eventBus));
    var prefetcher =
        new RemoteActionInputFetcher(
            reporter,
            "none",
            "none",
            cache,
            overlayFs.getPath(execRoot.asFragment()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.WRITABLE);
    overlayFs.beforeCommand(
        cache, prefetcher, reporter, "none", "none", () -> null, Duration.ofHours(1));
    try {
      var root = Directory.newBuilder();
      for (String name : ImmutableList.of("plain.txt", "run.sh", "helper.bzl")) {
        root.addFiles(
            FileNode.newBuilder()
                .setName(name)
                .setDigest(digest)
                .setIsExecutable(name.equals("run.sh")));
      }
      var repo = RepositoryName.create("repo");
      var tree = Tree.newBuilder().setRoot(root).build();
      assertThat(
              overlayFs.injectRemoteRepo(
                  repo,
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  mock(SkyFunction.Environment.class)))
          .isTrue();
      // helper.bzl is prefetched before the repository's presence marker is installed.
      assertThat(fs.getPath(externalDir.getRelative("repo/helper.bzl")).isExecutable()).isFalse();
      for (var node : root.getFilesList()) {
        var path = externalDir.getRelative("repo").getRelative(node.getName());
        var metadata = ((FileStatusWithMetadata) overlayFs.getPath(path).stat()).getMetadata();
        wait(
            prefetcher.prefetchFilesInterruptibly(
                action,
                ImmutableList.of(ActionInputHelper.fromPath(path)),
                unused -> metadata,
                Priority.MEDIUM,
                Reason.INPUTS));
        var localPath = fs.getPath(path);
        assertThat(localPath.isExecutable()).isEqualTo(node.getIsExecutable());
        assertThat(localPath.isWritable()).isFalse();
        assertThat(metadata.getContentsProxy())
            .isEqualTo(FileContentsProxy.create(localPath.stat()));
      }
      overlayFs.ensureMaterialized(repo, /* requester= */ null);
      assertThat(overlayFs.getPath(externalDir.getRelative("repo/plain.txt")).isExecutable())
          .isFalse();
      assertThat(overlayFs.getPath(externalDir.getRelative("repo/run.sh")).isExecutable()).isTrue();
    } finally {
      overlayFs.afterCommand();
    }
  }

  /**
   * Injects a repo with the given contents, which needs {@code helper.bzl} right away, below the
   * given directory and materializes all of it.
   */
  private void injectAndMaterializeRepo(
      FileSystem nativeFs, PathFragment externalDir, Directory.Builder root, Directory... children)
      throws Exception {
    injectAndMaterialize(
        nativeFs,
        externalDir,
        overlayFs ->
            overlayFs.ensureMaterialized(RepositoryName.create("repo"), /* requester= */ null),
        root,
        children);
  }

  private interface Materialization {
    void run(RemoteExternalOverlayFileSystem overlayFs) throws Exception;
  }

  private void injectAndMaterialize(
      FileSystem nativeFs,
      PathFragment externalDir,
      Materialization materialization,
      Directory.Builder root,
      Directory... children)
      throws Exception {
    byte[] contents = "contents".getBytes(UTF_8);
    var digest = digestUtil.compute(contents);
    root.addFiles(
        FileNode.newBuilder().setName("helper.bzl").setDigest(digest).setIsExecutable(true));
    var tree =
        Tree.newBuilder().setRoot(root).addAllChildren(ImmutableList.copyOf(children)).build();
    var cache =
        newCombinedCache(
            digestUtil, Map.of(HashCode.fromBytes(DigestUtil.toBinaryDigest(digest)), contents));
    var overlayFs = new RemoteExternalOverlayFileSystem(externalDir, nativeFs);
    var reporter = new Reporter(new EventBusEventHandler(eventBus));
    var tempDir = nativeFs.getPath(externalDir.replaceName("tmp"));
    tempDir.createDirectoryAndParents();
    var prefetcher =
        new RemoteActionInputFetcher(
            reporter,
            "none",
            "none",
            cache,
            overlayFs.getPath(externalDir.replaceName("exec")),
            new TempPathGenerator(tempDir),
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.WRITABLE);
    overlayFs.beforeCommand(
        cache, prefetcher, reporter, "none", "none", () -> null, Duration.ofHours(1));
    try {
      assertThat(
              overlayFs.injectRemoteRepo(
                  RepositoryName.create("repo"),
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  mock(SkyFunction.Environment.class)))
          .isTrue();
      materialization.run(overlayFs);
    } finally {
      overlayFs.afterCommand();
    }
  }

  @Test
  public void prefetchFiles_externalDirectoryBelowSymlinks_symlinksLeftAlone() throws Exception {
    // Creating symlinks requires special permissions on Windows.
    assumeTrue(OS.getCurrent() != OS.WINDOWS);
    var tmp = Files.createTempDirectory("storage");
    var realFs = new JavaIoFileSystem(HASH_FUNCTION);
    try {
      // The kernel resolves the target of `alias` to physical/dest, not to dest.
      for (String dir : ImmutableList.of("out", "physical/sub", "physical/dest/cache", "dest")) {
        Files.createDirectories(tmp.resolve(dir));
      }
      Files.createSymbolicLink(
          tmp.resolve("via"), java.nio.file.Path.of("physical/sub"));
      Files.createSymbolicLink(
          tmp.resolve("alias"), java.nio.file.Path.of("via/../dest"));
      Files.createSymbolicLink(
          tmp.resolve("out/external"), java.nio.file.Path.of("../alias/cache"));

      injectAndMaterializeRepo(
          realFs,
          PathFragment.create(tmp.toString()).getRelative("out/external"),
          Directory.newBuilder());

      assertThat(Files.readSymbolicLink(tmp.resolve("alias")).toString())
          .isEqualTo("via/../dest");
      assertThat(Files.list(tmp.resolve("dest"))).isEmpty();
      var file = tmp.resolve("physical/dest/cache/repo/helper.bzl");
      assertThat(Files.readString(file)).isEqualTo("contents");
      assertThat(Files.isExecutable(file)).isTrue();
    } finally {
      realFs.getPath(tmp.toString()).deleteTree();
    }
  }

  @Test
  public void prefetchFiles_externalRepoSymlinkToDirectory_plantedWithTargetType()
      throws Exception {
    var dir =
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("loop").setTarget("../a/loop"))
            .build();
    injectAndMaterializeRepo(
        fs,
        PathFragment.create("/output_base/external"),
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("0").setTarget("b/loop"))
            .addSymlinks(SymlinkNode.newBuilder().setName("a").setTarget("b"))
            .addSymlinks(SymlinkNode.newBuilder().setName("b").setTarget("dir"))
            .addDirectories(
                DirectoryNode.newBuilder().setName("dir").setDigest(digestUtil.compute(dir))),
        dir);

    var repo = PathFragment.create("/output_base/external/repo");
    // Following `0` passes through `b` and `a` before it turns out to be a loop. Each symlink is
    // planted after those its target passes through.
    var inOrder = inOrder(fs);
    inOrder
        .verify(fs)
        .createSymbolicLink(
            repo.getChild("b"), PathFragment.create("dir"), SymlinkTargetType.DIRECTORY);
    inOrder
        .verify(fs)
        .createSymbolicLink(
            repo.getChild("a"), PathFragment.create("b"), SymlinkTargetType.DIRECTORY);
    inOrder
        .verify(fs)
        .createSymbolicLink(
            repo.getChild("0"), PathFragment.create("b/loop"), SymlinkTargetType.UNSPECIFIED);
  }

  @Test
  public void ensureSubtreeMaterialized_longSymlinkChain_downloadsTarget() throws Exception {
    // Linux follows up to 40 symlinks in a path.
    var publicDir =
        Directory.newBuilder()
            .addSymlinks(SymlinkNode.newBuilder().setName("link0").setTarget("../x/link1"))
            .build();
    var x = Directory.newBuilder();
    for (int i = 1; i < 40; i++) {
      x.addSymlinks(
          SymlinkNode.newBuilder()
              .setName("link" + i)
              .setTarget(i == 39 ? "real" : "link" + (i + 1)));
    }
    x.addFiles(
        FileNode.newBuilder()
            .setName("real")
            .setDigest(digestUtil.compute("contents".getBytes(UTF_8))));
    var repo = PathFragment.create("/output_base/external/repo");

    injectAndMaterialize(
        fs,
        PathFragment.create("/output_base/external"),
        overlayFs -> overlayFs.ensureSubtreeMaterialized(repo.getChild("public")),
        Directory.newBuilder()
            .addDirectories(
                DirectoryNode.newBuilder()
                    .setName("public")
                    .setDigest(digestUtil.compute(publicDir)))
            .addDirectories(
                DirectoryNode.newBuilder().setName("x").setDigest(digestUtil.compute(x.build()))),
        publicDir,
        x.build());

    assertThat(FileSystemUtils.readContent(fs.getPath(repo.getRelative("x/real")), UTF_8))
        .isEqualTo("contents");
    assertThat(FileSystemUtils.readContent(fs.getPath(repo.getRelative("public/link0")), UTF_8))
        .isEqualTo("contents");
  }

  @Test
  public void prefetchFiles_keptRepoFileWithWrongContents_downloadedAgain() throws Exception {
    byte[] contents = "contents".getBytes(StandardCharsets.UTF_8);
    var digest = digestUtil.compute(contents);
    var tree =
        Tree.newBuilder()
            .setRoot(
                Directory.newBuilder()
                    .addFiles(FileNode.newBuilder().setName("file").setDigest(digest)))
            .build();
    var externalDir = PathFragment.create("/output_base/external");
    var file = externalDir.getRelative("repo/file");
    var hostFile = fs.getPath(file);
    var overlayFs = new RemoteExternalOverlayFileSystem(externalDir, fs);

    injectRepoAndPrefetchFile(overlayFs, contents, tree, file, /* expectedOnDisk= */ null);
    assertThat(FileSystemUtils.readContent(hostFile)).isEqualTo(contents);

    // Modified between two commands. The size stays the same, so only the digest tells.
    hostFile.setWritable(true);
    FileSystemUtils.writeContent(hostFile, StandardCharsets.UTF_8, "CONTENTS");

    injectRepoAndPrefetchFile(overlayFs, contents, tree, file, /* expectedOnDisk= */ "CONTENTS");
    assertThat(FileSystemUtils.readContent(hostFile)).isEqualTo(contents);
  }

  /**
   * Runs a command that looks up the repo with the given tree in the cache and downloads one of its
   * files as the input of an action.
   *
   * @param expectedOnDisk what the file on disk contains between the two, or null if there is none
   */
  private void injectRepoAndPrefetchFile(
      RemoteExternalOverlayFileSystem overlayFs,
      byte[] contents,
      Tree tree,
      PathFragment file,
      @Nullable String expectedOnDisk)
      throws Exception {
    var cache =
        newCombinedCache(
            digestUtil,
            Map.of(
                HashCode.fromBytes(DigestUtil.toBinaryDigest(digestUtil.compute(contents))),
                contents));
    var reporter = new Reporter(new EventBusEventHandler(eventBus));
    var prefetcher =
        new RemoteActionInputFetcher(
            reporter,
            "none",
            "none",
            cache,
            overlayFs.getPath(execRoot.asFragment()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.WRITABLE);
    overlayFs.beforeCommand(
        cache, prefetcher, reporter, "none", "none", () -> null, Duration.ofHours(1));
    try {
      assertThat(
              overlayFs.injectRemoteRepo(
                  RepositoryName.create("repo"),
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  mock(SkyFunction.Environment.class)))
          .isTrue();
      var hostFile = fs.getPath(file);
      assertThat(
              hostFile.exists()
                  ? FileSystemUtils.readContent(hostFile, StandardCharsets.UTF_8)
                  : null)
          .isEqualTo(expectedOnDisk);

      var metadata = ((FileStatusWithMetadata) overlayFs.getPath(file).stat()).getMetadata();
      wait(
          prefetcher.prefetchFilesInterruptibly(
              action,
              ImmutableList.of(ActionInputHelper.fromPath(file)),
              unused -> metadata,
              Priority.MEDIUM,
              Reason.INPUTS));
    } finally {
      overlayFs.afterCommand();
    }
  }

  @Test
  public void readRepoFile_whileMaterializationMovesItIntoPlace_waitsForMove() throws Exception {
    byte[] contents = "contents".getBytes(StandardCharsets.UTF_8);
    var digest = digestUtil.compute(contents);
    var cache =
        newCombinedCache(
            digestUtil, Map.of(HashCode.fromBytes(DigestUtil.toBinaryDigest(digest)), contents));
    var externalDir = PathFragment.create("/output_base/external");
    var overlayFs = new RemoteExternalOverlayFileSystem(externalDir, fs);
    var reporter = new Reporter(new EventBusEventHandler(eventBus));
    var prefetcher =
        new RemoteActionInputFetcher(
            reporter,
            "none",
            "none",
            cache,
            overlayFs.getPath(execRoot.asFragment()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.WRITABLE);
    var buildFile = externalDir.getRelative("repo/BUILD.bazel");
    var readContents = new AtomicReference<byte[]>();
    var reader =
        new TestThread(
            () -> readContents.set(FileSystemUtils.readContent(overlayFs.getPath(buildFile))));
    // Windows renames a file through a handle with delete access. The file is visible at its new
    // path before that handle is closed, but can't be opened by java.io in between.
    var renameHandleOpen = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (!invocation.getArgument(1).equals(buildFile)) {
                return invocation.callRealMethod();
              }
              renameHandleOpen.set(true);
              try {
                var result = invocation.callRealMethod();
                reader.start();
                // Keep the handle open until the reader has either finished or waits for a lock.
                awaitFinishedOrWaitingForLock(reader);
                return result;
              } finally {
                renameHandleOpen.set(false);
              }
            })
        .when(fs)
        .renameTo(any(), any());
    doAnswer(
            invocation -> {
              if (invocation.getArgument(0).equals(buildFile) && renameHandleOpen.get()) {
                throw new FileNotFoundException(
                    buildFile
                        + " (The process cannot access the file because it is being used by"
                        + " another process)");
              }
              return invocation.callRealMethod();
            })
        .when(fs)
        .getInputStream(any());
    overlayFs.beforeCommand(
        cache,
        prefetcher,
        reporter,
        "none",
        "none",
        () -> null,
        Duration.ofHours(1));
    try {
      var repo = RepositoryName.create("repo");
      var root =
          Directory.newBuilder()
              .addFiles(FileNode.newBuilder().setName("BUILD.bazel").setDigest(digest));
      var tree = Tree.newBuilder().setRoot(root).build();
      assertThat(
              overlayFs.injectRemoteRepo(
                  repo,
                  digestUtil.compute(tree),
                  tree,
                  "marker",
                  mock(SkyFunction.Environment.class)))
          .isTrue();

      overlayFs.ensureMaterialized(repo, /* requester= */ null);

      reader.joinAndAssertState(TestUtils.WAIT_TIMEOUT_MILLISECONDS);
      assertThat(readContents.get()).isEqualTo(contents);
    } finally {
      overlayFs.afterCommand();
    }
  }

  @Test
  public void rewoundActionOutput_execRootOnOverlayFileSystem_redownloaded() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact a = createRemoteArtifact("file", "hello world", metadata, cas);
    // When the remote repo contents cache is enabled, the exec root lies on the file system
    // overlaying the host file system that downloads are written to.
    RemoteExternalOverlayFileSystem overlayFs =
        new RemoteExternalOverlayFileSystem(PathFragment.create("/output_base/external"), fs);
    RemoteActionInputFetcher actionInputFetcher =
        new RemoteActionInputFetcher(
            new Reporter(new EventBusEventHandler(eventBus)),
            "none",
            "none",
            newCombinedCache(digestUtil, cas),
            overlayFs.getPath(execRoot.getPathString()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);

    wait(
        actionInputFetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));
    assertThat(FileSystemUtils.readContent(a.getPath(), StandardCharsets.UTF_8))
        .isEqualTo("hello world");

    // Rewinding deletes the output and requires it to be downloaded again.
    a.getPath().delete();
    actionInputFetcher.handleRewoundActionOutputs(ImmutableList.of(a));

    wait(
        actionInputFetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));
    assertThat(FileSystemUtils.readContent(a.getPath(), StandardCharsets.UTF_8))
        .isEqualTo("hello world");
  }

  @Test
  public void rewoundActionOutput_localDeletedAndNotInCache_lost() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Artifact a = createLocalArtifact("file", "hello world", metadata);
    AbstractActionInputPrefetcher prefetcher = createPrefetcher(new HashMap<>());

    // The action is rewound again and fails, which deletes its output.
    prefetcher.handleRewoundActionOutputs(ImmutableList.of(a));
    a.getPath().delete();

    var e =
        assertThrows(
            BulkTransferException.class,
            () ->
                wait(
                    prefetcher.prefetchFilesInterruptibly(
                        action,
                        metadata.keySet(),
                        metadata::get,
                        Priority.MEDIUM,
                        Reason.INPUTS)));

    assertThat(
            e.getLostArtifacts(execPath -> execPath.equals(a.getExecPath()) ? a : null)
                .byDigest()
                .values())
        .containsExactly(a);
  }

  @Test
  public void rewoundActionOutput_localDeletedAndConsumedThroughSymlinkArtifact_redownloaded()
      throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact target = createLocalArtifact("target", "hello world", metadata);
    FileArtifactValue targetMetadata = metadata.remove(target);
    cas.put(HashCode.fromBytes(targetMetadata.getDigest()), "hello world".getBytes(UTF_8));
    Path linkPath = artifactRoot.getRoot().getRelative("link");
    linkPath.createSymbolicLink(target.getPath());
    Artifact link = ActionsTestUtil.createArtifact(artifactRoot, linkPath);
    metadata.put(
        link,
        FileArtifactValue.createFromExistingWithResolvedPath(
            targetMetadata, target.getPath().asFragment()));
    AbstractActionInputPrefetcher prefetcher = createPrefetcher(cas);

    // Only the action that generates the target is rewound, so the symlink still exists.
    prefetcher.handleRewoundActionOutputs(ImmutableList.of(target));
    target.getPath().delete();

    wait(
        prefetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));

    assertThat(linkPath.isSymbolicLink()).isTrue();
    assertThat(FileSystemUtils.readContent(linkPath, UTF_8)).isEqualTo("hello world");
  }

  @Test
  public void rewoundActionOutput_deletedTreeWithSubdirectory_redownloaded() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Pair<TreeArtifact, ImmutableList<TreeFileArtifact>> treeAndChildren =
        createRemoteTreeArtifact(
            "tree",
            /* localContentMap= */ ImmutableMap.of(),
            /* remoteContentMap= */ ImmutableMap.of("sub/dir/file", "hello world"),
            metadata,
            cas);
    TreeArtifact tree = treeAndChildren.getFirst();
    Artifact file = treeAndChildren.getSecond().get(0);
    AbstractActionInputPrefetcher prefetcher = createPrefetcher(cas);
    wait(
        prefetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));
    assertThat(file.getPath().exists()).isTrue();

    prefetcher.handleRewoundActionOutputs(ImmutableList.of(tree));
    tree.getPath().deleteTree();
    wait(
        prefetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));

    assertThat(FileSystemUtils.readContent(file.getPath(), UTF_8)).isEqualTo("hello world");
  }

  @Test
  public void prefetchFiles_execRootOnOverlayFileSystem_replacesParentFile() throws Exception {
    Map<ActionInput, FileArtifactValue> metadata = new HashMap<>();
    Map<HashCode, byte[]> cas = new HashMap<>();
    Artifact a = createRemoteArtifact("dir/file", "hello world", metadata, cas);
    FileSystemUtils.writeContent(a.getPath().getParentDirectory(), StandardCharsets.UTF_8, "stale");
    RemoteExternalOverlayFileSystem overlayFs =
        new RemoteExternalOverlayFileSystem(PathFragment.create("/output_base/external"), fs);
    RemoteActionInputFetcher actionInputFetcher =
        new RemoteActionInputFetcher(
            new Reporter(new EventBusEventHandler(eventBus)),
            "none",
            "none",
            newCombinedCache(digestUtil, cas),
            overlayFs.getPath(execRoot.getPathString()),
            tempPathGenerator,
            DUMMY_REMOTE_OUTPUT_CHECKER,
            ActionOutputDirectoryHelper.createForTesting(),
            OutputPermissions.READONLY);

    wait(
        actionInputFetcher.prefetchFilesInterruptibly(
            action, metadata.keySet(), metadata::get, Priority.MEDIUM, Reason.INPUTS));

    assertThat(FileSystemUtils.readContent(a.getPath(), StandardCharsets.UTF_8))
        .isEqualTo("hello world");
  }

  /** Creates an artifact with the metadata of the output of a locally executed action. */
  private Artifact createLocalArtifact(
      String rootRelativePath, String contents, Map<ActionInput, FileArtifactValue> metadata)
      throws IOException {
    Path path = artifactRoot.getRoot().getRelative(rootRelativePath);
    path.getParentDirectory().createDirectoryAndParents();
    FileSystemUtils.writeContent(path, UTF_8, contents);
    Artifact artifact = ActionsTestUtil.createArtifact(artifactRoot, path);
    metadata.put(
        artifact,
        FileArtifactValue.createForNormalFile(
            path.getDigest(), FileContentsProxy.create(path.stat()), path.getFileSize()));
    return artifact;
  }

  private CombinedCache newCombinedCache(DigestUtil digestUtil, Map<HashCode, byte[]> cas) {
    Map<Digest, byte[]> cacheEntries = Maps.newHashMapWithExpectedSize(cas.size());
    for (Map.Entry<HashCode, byte[]> entry : cas.entrySet()) {
      cacheEntries.put(
          DigestUtil.buildDigest(entry.getKey().asBytes(), entry.getValue().length),
          entry.getValue());
    }
    return newCombinedCache(digestUtil, new InMemoryCacheClient(cacheEntries));
  }

  private static CombinedCache newCombinedCache(
      DigestUtil digestUtil, InMemoryCacheClient cacheClient) {
    return new CombinedCache(
        cacheClient,
        /* diskCacheClient= */ null,
        /* symlinkTemplate= */ null,
        digestUtil,
        /* chunkingFunction= */ null,
        new ChunkLocationMap());
  }
}
