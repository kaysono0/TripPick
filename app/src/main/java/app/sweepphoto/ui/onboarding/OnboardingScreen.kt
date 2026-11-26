package app.sweepphoto.ui.onboarding

import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.sweepphoto.R
import app.sweepphoto.ui.theme.SweepTheme
import kotlinx.coroutines.launch

private const val PAGE_COUNT = 3
private const val RECOMMENDED_INDEX = 0

private val DemoShots = listOf(
    R.drawable.onb_pick_01,
    R.drawable.onb_skip_01,
    R.drawable.onb_skip_02,
    R.drawable.onb_skip_03
)

/**
 * First-run intro: three pages shown once per install, before the privacy consent screen.
 * Skip and the last-page button both call [onDone]; the caller persists the marker.
 */
@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors
    val pagerState = rememberPagerState(pageCount = { PAGE_COUNT })
    val scope = rememberCoroutineScope()
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }
    val isLast = pagerState.currentPage == PAGE_COUNT - 1
    val actionLabel = stringResource(
        if (isLast) R.string.onboarding_start else R.string.onboarding_continue
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 12.dp, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.app_name),
                fontFamily = FontFamily.Serif,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onBackground
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDone) {
                Text(
                    text = stringResource(R.string.onboarding_skip),
                    fontSize = 13.sp,
                    color = scheme.onSurfaceVariant
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f)
        ) { page ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 20.dp)
            ) {
                when (page) {
                    0 -> SelectPage()
                    1 -> LocalPage()
                    else -> FreePage()
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            PageDots(
                current = pagerState.currentPage,
                active = colors.accent,
                inactive = scheme.outlineVariant
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    if (isLast) {
                        onDone()
                    } else {
                        scope.launch {
                            val next = pagerState.currentPage + 1
                            if (reduceMotion) {
                                pagerState.scrollToPage(next)
                            } else {
                                pagerState.animateScrollToPage(next)
                            }
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = scheme.primary,
                    contentColor = scheme.onPrimary
                )
            ) {
                Text(text = actionLabel, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun PageDots(current: Int, active: Color, inactive: Color) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(PAGE_COUNT) { index ->
            Box(
                modifier = Modifier
                    .width(if (index == current) 20.dp else 7.dp)
                    .height(7.dp)
                    .clip(CircleShape)
                    .background(if (index == current) active else inactive)
            )
        }
    }
}

@Composable
private fun Headline(text: String) {
    Text(
        text = text,
        fontFamily = FontFamily.Serif,
        fontSize = 31.sp,
        lineHeight = 39.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.4).sp,
        color = MaterialTheme.colorScheme.onBackground
    )
}

@Composable
private fun Body(text: String) {
    Text(
        text = text,
        fontSize = 14.sp,
        lineHeight = 23.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

/* ---------------- 01 · 自动挑片 ---------------- */

@Composable
private fun SelectPage() {
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors

    Text(
        text = stringResource(R.string.onboarding_algo_kicker),
        fontSize = 10.5.sp,
        letterSpacing = 1.6.sp,
        fontWeight = FontWeight.Medium,
        color = colors.spark
    )
    Spacer(Modifier.height(10.dp))
    Headline(stringResource(R.string.onboarding_select_title))
    Spacer(Modifier.height(8.dp))
    Body(stringResource(R.string.onboarding_select_body))
    Spacer(Modifier.height(22.dp))
    PhotoWall()
    Spacer(Modifier.height(12.dp))
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_select_group),
            fontSize = 12.5.sp,
            color = scheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = stringResource(R.string.onboarding_select_pick),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.accent
        )
    }
}

@Composable
private fun PhotoWall() {
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors

    BoxWithConstraints {
        val columns = 2
        val gap = 10.dp
        val cell = (maxWidth - gap * (columns - 1)) / columns
        val rows = (DemoShots.size + columns - 1) / columns
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in 0 until rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (column in 0 until columns) {
                        val index = row * columns + column
                        if (index >= DemoShots.size) continue
                        if (index == RECOMMENDED_INDEX) {
                            PickedCell(DemoShots[index], cell, colors.accent)
                        } else {
                            Image(
                                painter = painterResource(DemoShots[index]),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(cell)
                                    .clip(RoundedCornerShape(5.dp))
                                    .alpha(0.72f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickedCell(resId: Int, cell: androidx.compose.ui.unit.Dp, accent: Color) {
    Box(modifier = Modifier.size(cell).scale(1.05f)) {
        Image(
            painter = painterResource(resId),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(5.dp))
                .border(2.5.dp, accent, RoundedCornerShape(5.dp))
        )
        Box(
            modifier = Modifier
                .padding(4.dp)
                .size(16.dp)
                .background(accent, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = density.density, fontScale = 1f)
            ) {
                Text(text = "★", fontSize = 9.sp, color = Color.White)
            }
        }
    }
}

/* ---------------- 02 · 本机处理 ---------------- */

@Composable
private fun LocalPage() {
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors

    Headline(stringResource(R.string.onboarding_local_title))
    Spacer(Modifier.height(8.dp))
    Body(stringResource(R.string.onboarding_local_body))
    Spacer(Modifier.height(28.dp))

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .width(296.dp)
                .height(392.dp)
                .rotate(-1.6f)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White, RoundedCornerShape(6.dp))
                    .padding(7.dp)
            ) {
                Image(
                    painter = painterResource(R.drawable.onb_photo_01),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(2.dp))
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 20.dp, y = 20.dp)
                    .rotate(6f)
                    .size(66.dp)
                    .background(colors.spark, CircleShape)
                    .border(1.5.dp, Color.White.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = stringResource(R.string.onboarding_local_seal),
                        fontFamily = FontFamily.Serif,
                        fontSize = 13.sp,
                        color = Color.White
                    )
                    Text(
                        text = stringResource(R.string.onboarding_local_seal_sub),
                        fontFamily = FontFamily.Serif,
                        fontSize = 13.sp,
                        color = Color.White
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(26.dp))
    Text(
        text = stringResource(R.string.onboarding_local_note),
        modifier = Modifier.fillMaxWidth(),
        fontSize = 13.sp,
        color = scheme.onSurfaceVariant,
        textAlign = androidx.compose.ui.text.style.TextAlign.Center
    )
}

/* ---------------- 03 · 功能免费与开源 ---------------- */

@Composable
private fun FreePage() {
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors

    Headline(stringResource(R.string.onboarding_free_title))
    Spacer(Modifier.height(8.dp))
    Body(stringResource(R.string.onboarding_free_body))
    Spacer(Modifier.height(26.dp))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.card)
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(20.dp))
    ) {
        SpecRow(
            glyph = "¥",
            title = stringResource(R.string.onboarding_free_limit_title),
            body = stringResource(R.string.onboarding_free_limit_body)
        )
        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
        SpecRow(
            glyph = "</>",
            title = stringResource(R.string.onboarding_free_oss_title),
            body = stringResource(R.string.onboarding_free_oss_body)
        )
        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
        SpecRow(
            glyph = "无",
            title = stringResource(R.string.onboarding_free_account_title),
            body = stringResource(R.string.onboarding_free_account_body)
        )
    }
}

@Composable
private fun SpecRow(glyph: String, title: String, body: String) {
    val scheme = MaterialTheme.colorScheme
    val colors = SweepTheme.colors

    Row(modifier = Modifier.padding(horizontal = 20.dp, vertical = 17.dp)) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .background(colors.accentSoft, RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center
        ) {
            val glyphDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = glyphDensity.density, fontScale = 1f)
            ) {
                Text(
                    text = glyph,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.accent
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onBackground
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = body,
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = scheme.onSurfaceVariant
            )
        }
    }
}
