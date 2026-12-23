package com.museumglasses.guide.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.museumglasses.guide.Routes
import com.museumglasses.guide.container
import com.museumglasses.guide.ui.components.CenteredHint
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline

/** 我的参观：本机记录，按时间倒序。 */
@Composable
fun HistoryScreen(nav: NavController) {
    val app = container()
    val records by app.history.records.collectAsState()
    Column(Modifier.fillMaxSize()) {
        GuideTopBar("我的参观", onBack = { nav.popBackStack() })
        LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
            if (records.isEmpty()) item { CenteredHint("还没有讲解记录。") }
            items(records, key = { it.id }) { r ->
                VisitRow(r) { nav.navigate(Routes.exhibit(r.id)) }
                Hairline()
            }
        }
    }
}
