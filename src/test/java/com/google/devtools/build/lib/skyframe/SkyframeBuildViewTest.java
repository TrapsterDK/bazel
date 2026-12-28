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
package com.google.devtools.build.lib.skyframe;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link SkyframeBuildView}. */
@RunWith(JUnit4.class)
public final class SkyframeBuildViewTest {
  private final MemoryMXBean memory = mock(MemoryMXBean.class);

  @Test
  public void heapHasRoom_usedMemoryIsBelowLimit_doesNotCollectGarbage() {
    when(memory.getHeapMemoryUsage()).thenReturn(heapWithUsed(400));

    assertThat(SkyframeBuildView.heapHasRoomForAnotherAnalysis(50, memory)).isTrue();

    verify(memory, never()).gc();
  }

  @Test
  public void heapHasRoom_garbageExceedsLimit_judgesLiveMemory() {
    when(memory.getHeapMemoryUsage()).thenReturn(heapWithUsed(900), heapWithUsed(400));

    assertThat(SkyframeBuildView.heapHasRoomForAnotherAnalysis(50, memory)).isTrue();

    verify(memory).gc();
  }

  @Test
  public void heapHasNoRoom_liveMemoryExceedsLimit() {
    when(memory.getHeapMemoryUsage()).thenReturn(heapWithUsed(900), heapWithUsed(600));

    assertThat(SkyframeBuildView.heapHasRoomForAnotherAnalysis(50, memory)).isFalse();
  }

  private static MemoryUsage heapWithUsed(long used) {
    return new MemoryUsage(/* init= */ 0, used, /* committed= */ 1000, /* max= */ 1000);
  }
}
