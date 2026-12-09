/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 *
 * Jotter is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Jotter is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Jotter.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.jotter.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Atena palette used when the wallpaper is not the source of the theme.
 *
 * The accent is the ecosystem amber. On a dark surface it is bright enough to
 * be text/icon on its own; on a light surface only the deep tone has contrast,
 * so the two themes use different weights of the same color. The base is the
 * same ink black/white used by the desktop apps, which is what makes the amber
 * stand out without a second saturated color.
 */
private val Amber = Color(0xFFF0B429)
private val AmberDeep = Color(0xFF8A5A00)

fun atenaDarkColorScheme(): ColorScheme = darkColorScheme(
    primary = Amber,
    onPrimary = Color(0xFF101218),
    primaryContainer = Color(0xFF5C3F00),
    onPrimaryContainer = Color(0xFFFFDF9E),
    inversePrimary = AmberDeep,
    secondary = Color(0xFFE0C68A),
    onSecondary = Color(0xFF101218),
    secondaryContainer = Color(0xFF40331A),
    onSecondaryContainer = Color(0xFFF5E3C0),
    tertiary = Color(0xFFD8B36A),
    onTertiary = Color(0xFF101218),
    tertiaryContainer = Color(0xFF3F2E10),
    onTertiaryContainer = Color(0xFFF5DFB4),
    background = Color(0xFF101218),
    onBackground = Color(0xFFE8F0F1),
    surface = Color(0xFF101218),
    onSurface = Color(0xFFE8F0F1),
    surfaceVariant = Color(0xFF191C24),
    onSurfaceVariant = Color(0xFF8D9EA3),
    surfaceTint = Amber,
    inverseSurface = Color(0xFFE8F0F1),
    inverseOnSurface = Color(0xFF101218),
    outline = Color(0xFF4D5A5F),
    outlineVariant = Color(0xFF262A31),
    error = Color(0xFFEB7680),
    onError = Color(0xFF101218),
    errorContainer = Color(0xFF4A1F22),
    onErrorContainer = Color(0xFFFFDADB),
    scrim = Color.Black,
    surfaceBright = Color(0xFF262A31),
    surfaceDim = Color(0xFF07080B),
    surfaceContainerLowest = Color(0xFF07080B),
    surfaceContainerLow = Color(0xFF14161C),
    surfaceContainer = Color(0xFF191C24),
    surfaceContainerHigh = Color(0xFF1F222A),
    surfaceContainerHighest = Color(0xFF262A31)
)

fun atenaLightColorScheme(): ColorScheme = lightColorScheme(
    primary = AmberDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF8E3B0),
    onPrimaryContainer = Color(0xFF2B1B00),
    inversePrimary = Amber,
    secondary = Color(0xFF6F5B2E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF2E4C8),
    onSecondaryContainer = Color(0xFF241A00),
    tertiary = Color(0xFF6F5B2E),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF2E4C8),
    onTertiaryContainer = Color(0xFF241A00),
    background = Color(0xFFFCFCFC),
    onBackground = Color(0xFF232629),
    surface = Color(0xFFFCFCFC),
    onSurface = Color(0xFF232629),
    surfaceVariant = Color(0xFFEFF0F1),
    onSurfaceVariant = Color(0xFF5A5E63),
    surfaceTint = AmberDeep,
    inverseSurface = Color(0xFF232629),
    inverseOnSurface = Color(0xFFFCFCFC),
    outline = Color(0xFF8A8E93),
    outlineVariant = Color(0xFFD5D8DB),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    scrim = Color.Black,
    surfaceBright = Color(0xFFFFFFFF),
    surfaceDim = Color(0xFFE4E6E9),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F7F8),
    surfaceContainer = Color(0xFFF1F2F3),
    surfaceContainerHigh = Color(0xFFEBECEE),
    surfaceContainerHighest = Color(0xFFE4E6E9)
)
