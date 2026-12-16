package com.kit.video.sample.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kit.video.feed.FeedPlayerManager
import com.kit.video.feed.FeedPlayerView
import com.kit.video.sample.media.SampleMediaCatalog

@Composable
fun FeedScreen(
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    val videoList = remember { SampleMediaCatalog.feedSources }

    val exoManager = remember(lifecycleOwner, context) {
        FeedPlayerManager(lifecycleOwner, context)
    }

    DisposableEffect(exoManager) {
        onDispose {
            exoManager.release()
        }
    }

    val pagerState = rememberPagerState(pageCount = { videoList.size })
    // 记录上一次真正预热的页面 Index，避免回弹时重复预加载
    var lastPreloadedPage by remember { mutableIntStateOf(-1) }

    // 关键沉降优化 + 双向预加载队列 (Bidirectional Preload Queue)：
    // 只有在手指停止拖拽 (!isScrollInProgress) 且真正沉降到新 Page 时，触发上下双向 2MB 预拉取。
    LaunchedEffect(pagerState.settledPage, pagerState.isScrollInProgress) {
        if (!pagerState.isScrollInProgress) {
            val settledPage = pagerState.settledPage
            if (settledPage != lastPreloadedPage) {
                lastPreloadedPage = settledPage
                val prevItem = videoList.getOrNull(settledPage - 1)
                val nextItem = videoList.getOrNull(settledPage + 1)
                exoManager.preloadBidirectional(
                    prevVideoUrl = prevItem?.primaryUrl,
                    nextVideoUrl = nextItem?.primaryUrl
                )
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            VerticalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize()
            ) { page ->
                val item = videoList[page]
                val isSettledPage = page == pagerState.settledPage && !pagerState.isScrollInProgress
                Box(modifier = Modifier.fillMaxSize()) {
                    FeedPlayerView(
                        manager = exoManager,
                        url = item.primaryUrl,
                        isActivePage = isSettledPage,
                        showOverlay = true,
                        modifier = Modifier.fillMaxSize()
                    )

                    // 视频底部信息界面
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                brush = Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))
                                )
                            )
                            .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 36.dp)
                    ) {
                        Text(
                            text = item.author,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.LightGray,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        Text(
                            text = "${item.codec} · Swipe up · ${page + 1}/${videoList.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.Gray,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }

            // 顶部返回操作栏
            IconButton(
                onClick = onBackClick,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(top = 20.dp, start = 16.dp)
                    .background(Color.Black.copy(alpha = 0.5f), shape = CircleShape)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
        }
    }
}
