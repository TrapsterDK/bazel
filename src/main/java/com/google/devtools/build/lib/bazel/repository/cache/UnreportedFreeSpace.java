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
 * little. So this is never more than the checks deleted or half of the space to keep free, or the
 * disk could fill up although each check found enough, and must only be kept for one command.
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
   * @param usable the free space that the file system reports now
   * @param missing how many bytes the check still has to delete
   * @param deleted the size of the entries that the check deleted, plus {@link #bytes} at its start
   */
  void update(long minFreeSpace, long usable, long missing, long deleted) {
    long unreported = Math.max(0, minFreeSpace - usable - missing);
    bytes = Math.min(unreported, Math.min(deleted, minFreeSpace / 2));
  }
}
