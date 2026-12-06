package com.gathin.tvhome.ui.weather

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.gathin.tvhome.R

// PingFang SC, weather page only (user decision 2026-12-04): the rest of
// the app keeps Inter. Three static weights, one file each — no
// variable-font variation settings (FontVariation) like inter() in
// Theme.kt, because PingFang ships as separate static files. All weather
// text (page + Top Shelf preview, Chinese and Latin/digits alike) uses
// this family; the weights are picked per role at each call site.
val PingFang: FontFamily = FontFamily(
    Font(R.font.pingfang_sc_regular, FontWeight.W400),
    Font(R.font.pingfang_sc_medium, FontWeight.W500),
    Font(R.font.pingfang_sc_semibold, FontWeight.W600),
)
