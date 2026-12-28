// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.buildeventstream;

import static com.google.common.truth.Truth.assertThat;
import static com.google.devtools.build.lib.util.StringEncoding.unicodeToInternal;

import com.google.common.collect.ImmutableList;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.vfs.PathFragment;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link BuildEventIdUtil}. */
@RunWith(JUnit4.class)
public final class BuildEventIdUtilTest {

  private static final Label LABEL =
      Label.parseCanonicalUnchecked(unicodeToInternal("//pkg:my_helper_ü"));

  @Test
  public void labelsAreUnicodeStrings() {
    assertThat(BuildEventIdUtil.targetConfigured(LABEL).getTargetConfigured().getLabel())
        .isEqualTo("//pkg:my_helper_ü");
  }

  @Test
  public void aspectsAreUnicodeStrings() {
    String aspect = unicodeToInternal("//pkg:ü.bzl%aspect");

    assertThat(BuildEventIdUtil.aspectConfigured(LABEL, aspect).getTargetConfigured().getAspect())
        .isEqualTo("//pkg:ü.bzl%aspect");
    assertThat(
            BuildEventIdUtil.aspectCompleted(LABEL, BuildEventIdUtil.nullConfigurationId(), aspect)
                .getTargetCompleted()
                .getAspect())
        .isEqualTo("//pkg:ü.bzl%aspect");
  }

  @Test
  public void targetPatternsAreUnicodeStrings() {
    assertThat(
            BuildEventIdUtil.targetPatternExpanded(
                    ImmutableList.of("//foo/...", unicodeToInternal("//ü/...")))
                .getPattern()
                .getPatternList())
        .containsExactly("//foo/...", "//ü/...")
        .inOrder();
  }

  @Test
  public void primaryOutputsAreUnicodeStrings() {
    PathFragment path = PathFragment.create(unicodeToInternal("bazel-out/bin/pkg/ü"));

    assertThat(BuildEventIdUtil.actionCompleted(path).getActionCompleted().getPrimaryOutput())
        .isEqualTo("bazel-out/bin/pkg/ü");
  }
}
