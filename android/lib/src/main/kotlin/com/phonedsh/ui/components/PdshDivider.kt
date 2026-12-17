// PdshDivider: the hairline.
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp

/**
 * `stroke.hairline` in `border.default`. [inset] is the left indent (0 by default;
 * rows pass the title's start). Decorative: it carries no accessibility node.
 */
@Composable
public fun PdshDivider(modifier: Modifier = Modifier, inset: Dp = DsSpace.s0) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = inset)
            .height(DsSize.hairline)
            .background(PdshDs.colors.borderDefault)
            .testTag(PdshDsTags.DIVIDER),
    )
}
