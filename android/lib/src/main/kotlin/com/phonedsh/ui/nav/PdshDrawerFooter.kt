// Shared fixed bottom "Me" footer bar for BotDrawer & HomeDrawer (BUG-AND-730).
// SPDX-License-Identifier: MIT
package com.phonedsh.ui.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phonedsh.ui.icon.PdshIcon
import com.phonedsh.ui.icon.PdshIconView
import com.phonedsh.ui.theme.LocalUiTokens
import com.phonedsh.ui.theme.LocalUiType

/**
 * Pinned bottom "Me / 我的" entry shared by [HomeDrawer] and `BotDrawer`
 * after removing the bottom `HomeTabBar` (BUG-AND-730 Scheme A).
 */
@Composable
public fun PdshDrawerMeFooter(
    onClick: () -> Unit,
    isEnglish: Boolean,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalUiTokens.current
    val type = LocalUiType.current
    val label = if (isEnglish) "Me" else "我的"
    val rowShape = RoundedCornerShape(12.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(tokens.colors.page)
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(tokens.colors.borderList),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .height(48.dp)
                .clip(rowShape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics(mergeDescendants = true) { contentDescription = label }
                .testTag(tag)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.userBubble),
                contentAlignment = Alignment.Center,
            ) {
                PdshIconView(
                    icon = PdshIcon.PERSON_CIRCLE,
                    size = 19.dp,
                    tint = tokens.colors.textPrimary,
                    contentDescription = null,
                )
            }
            BasicText(
                text = label,
                style = type.body.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = tokens.colors.textPrimary,
                ),
            )
            Spacer(Modifier.weight(1f))
            PdshIconView(
                icon = PdshIcon.GEAR,
                size = 17.dp,
                tint = tokens.colors.textSecondary,
                contentDescription = null,
            )
            PdshIconView(
                icon = PdshIcon.CHEVRON_RIGHT,
                size = 13.dp,
                tint = tokens.colors.textPlaceholder,
                contentDescription = null,
            )
        }
    }
}
