// Copyright 2026 The Bazel Authors. All rights reserved.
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

package com.google.devtools.build.lib.bazel.repository.cache;

/**
 * How many bytes the free disk space checks of one command deleted that the file system doesn't
 * report as free yet. APFS, btrfs and ZFS may free the space of a deleted file much later, and each
 * check would delete the same amount again until then.
 *
 * <p>If other processes used up the space instead, which looks the same, the checks delete too
 * little, and the disk could fill up although each check found enough. So this is never more than
 * the checks deleted, it is zero once the free space grew during a check, since the file system
 * then seems to report deleted files, and it must only be kept for one command.
 *
 * <p>Two cases remain. If a file system that frees space late reports some of it during a check,
 * the next check deletes what is still unreported again. And if other processes write at least as
 * much during every check as it deletes, the free space can still sink.
 */
final class UnreportedFreeSpace {
  private long bytes;

  long bytes() {
    return bytes;
  }

  /**
   * Returns how many bytes a check has to delete.
   *
   * @param usable the free space that the file system reports now
   */
  long missing(long minFreeSpace, long usable) {
    long missing = Math.max(0, minFreeSpace - usable);
    bytes = Math.min(bytes, missing);
    return missing - bytes;
  }

  /**
   * Updates this after a check deleted entries.
   *
   * @param usableAtStart the free space before the check deleted entries
   * @param usable the free space that the file system reports now
   * @param missing how many bytes the check still has to delete
   * @param deleted the size of the entries that the check deleted, plus {@link #bytes} at its start
   */
  void update(
      long minFreeSpace, long usableAtStart, long usable, long missing, long deleted) {
    long unreported = Math.max(0, minFreeSpace - usable - missing);
    bytes = usable > usableAtStart ? 0 : Math.min(unreported, deleted);
  }
}
