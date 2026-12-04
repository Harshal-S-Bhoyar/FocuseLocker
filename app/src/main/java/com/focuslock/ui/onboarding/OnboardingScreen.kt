package com.focuslock.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Image
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import com.focuslock.ui.common.CyberpunkLoadingIndicator
import com.focuslock.ui.common.FullScreenBannerLoader
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.focuslock.R

/**
 * Stateless composable — receives state and callbacks only.
 * No logic here per architecture rules.
 */
@Composable
fun OnboardingScreen(
    onNavigateToPermissions: () -> Unit,
    onNavigateToActiveSession: () -> Unit,
    onNavigateToCategorySelection: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val context = androidx.compose.ui.platform.LocalContext.current
    // Handle one-time navigation events: navigate first, then consume, so a
    // recomposition or recreation between the two cannot drop the navigation.
    LaunchedEffect(state.event) {
        when (state.event) {
            is OnboardingEvent.NavigateToPermissions -> {
                onNavigateToPermissions()
                viewModel.onEventConsumed()
            }
            is OnboardingEvent.NavigateToActiveSession -> {
                onNavigateToActiveSession()
                viewModel.onEventConsumed()
            }
            is OnboardingEvent.NavigateToCategorySelection -> {
                onNavigateToCategorySelection()
                viewModel.onEventConsumed()
            }
            is OnboardingEvent.NavigateToPermissionRepair -> {
                context.startActivity(com.focuslock.ui.overlay.PermissionRepairActivity.createIntent(context))
                viewModel.onEventConsumed()
            }
            is OnboardingEvent.StartPermissionEnforcement -> {
                com.focuslock.service.overlay.PermissionEnforcementService.start(context)
                onNavigateToActiveSession()
                viewModel.onEventConsumed()
            }
            null -> Unit
        }
    }

    OnboardingContent(
        isLoading = state.isLoading,
        error = state.error,
        onGetStartedClicked = viewModel::onGetStartedClicked,
        onRetryClicked = viewModel::retry
    )
}

@Composable
private fun OnboardingContent(
    isLoading: Boolean,
    error: String?,
    onGetStartedClicked: () -> Unit,
    onRetryClicked: () -> Unit
) {
    // Defer heavy first-frame GPU work (radial glow shader, SrcAtop blend, Lottie)
    // until after the lightweight text + progress paint.
    var showHeavyVisuals by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        showHeavyVisuals = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (error != null) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(16.dp))
            TextButton(onClick = onRetryClicked) {
                Text(stringResource(R.string.startup_error_retry))
            }
            return
        }
        if (isLoading) {
            Text(
                text = stringResource(R.string.startup_loading_message),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f)
            )
            Spacer(modifier = Modifier.height(16.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(16.dp))
            // Lottie composition + first-frame GPU upload deferred until after text + indicator paint.
            if (showHeavyVisuals) {
                FullScreenBannerLoader(modifier = Modifier.fillMaxSize())
            }
            return
        }

        Box(contentAlignment = Alignment.Center) {
            if (showHeavyVisuals) {
                // ponytail: Radial gradient glow replaces heavy RenderEffect blur to prevent first-frame GPU stall
                Box(
                    modifier = Modifier
                        .size(130.dp)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    com.focuslock.ui.theme.GlowCyan.copy(alpha = 0.45f),
                                    Color.Transparent
                                )
                            )
                        )
                )
                // 3D Textured foreground icon
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    modifier = Modifier
                        .size(100.dp)
                        .graphicsLayer(alpha = 0.99f)
                        .drawWithCache {
                            val brush = Brush.linearGradient(
                                colors = listOf(
                                    Color.White,
                                    com.focuslock.ui.theme.CyanPrimary,
                                    com.focuslock.ui.theme.VioletSecondary
                                )
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush, blendMode = BlendMode.SrcAtop)
                            }
                        },
                    tint = Color.White
                )
            } else {
                // First-frame placeholder: same size/tint, no shader or blend work.
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(100.dp),
                    tint = Color.White
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))

        Text(
            text = stringResource(R.string.onboarding_title),
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.onboarding_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = stringResource(R.string.onboarding_description),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f)
        )

        Spacer(modifier = Modifier.height(48.dp))

        com.focuslock.ui.components.PrimaryButton(
            onClick = onGetStartedClicked,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            label = stringResource(R.string.onboarding_get_started)
        )
    }
}
