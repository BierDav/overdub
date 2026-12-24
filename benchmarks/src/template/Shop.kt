package app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A screen as many apps have it. The benchmarks copy it to get an app of any size. */
data class ShopProduct(
    val id: Int,
    val name: String,
    val cents: Int,
    val tags: List<String>,
    val isFavorite: Boolean = false,
)

enum class ShopOrder(val title: String) {
    NAME("By name"),
    PRICE("By price"),
}

class ShopState(products: List<ShopProduct>) {
    var products by mutableStateOf(products)
    var query by mutableStateOf("")
    var order by mutableStateOf(ShopOrder.NAME)
    var onlyFavorites by mutableStateOf(false)
    var cart by mutableStateOf(emptyMap<Int, Int>())

    val visible: List<ShopProduct>
        get() {
            val found = products.filter { product ->
                (!onlyFavorites || product.isFavorite) &&
                    (query.isBlank() || product.name.contains(query, ignoreCase = true))
            }
            return when (order) {
                ShopOrder.NAME -> found.sortedBy { it.name }
                ShopOrder.PRICE -> found.sortedWith(compareBy({ it.cents }, { it.name }))
            }
        }

    val total: Int
        get() = products.sumOf { it.cents * (cart[it.id] ?: 0) }

    fun toggle(id: Int) {
        products = products.map { if (it.id == id) it.copy(isFavorite = !it.isFavorite) else it }
    }

    fun add(id: Int) {
        cart = cart + (id to (cart[id] ?: 0) + 1)
    }
}

fun shopProducts(count: Int = 40): List<ShopProduct> = List(count) { i ->
    ShopProduct(
        id = i,
        name = "Product ${(i * 37) % count}",
        cents = 199 + (i * 7919) % 5000,
        tags = listOf("new", "sale", "green").filterIndexed { n, _ -> (i shr n) and 1 == 1 },
        isFavorite = i % 5 == 0,
    )
}

fun shopPrice(cents: Int): String = "${cents / 100}.${(cents % 100).toString().padStart(2, '0')} €"

@Composable
fun Shop(state: ShopState = remember { ShopState(shopProducts()) }) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ShopHeader(state)
        HorizontalDivider()
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(state.visible, key = { it.id }) { product ->
                ShopRow(product, state.cart[product.id] ?: 0, { state.toggle(product.id) }) {
                    state.add(product.id)
                }
            }
        }
        ShopFooter(state)
    }
}

@Composable
private fun ShopHeader(state: ShopState) {
    Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
        Text("Our products", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            state.query,
            { state.query = it },
            Modifier.fillMaxWidth(),
            label = { Text("Search") },
            singleLine = true,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Only favorites", Modifier.weight(1f))
            Switch(state.onlyFavorites, { state.onlyFavorites = it })
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (order in ShopOrder.entries) {
                val isSelected = order == state.order
                Text(
                    order.title,
                    Modifier.clip(CircleShape)
                        .background(if (isSelected) Color(0xFFF2452F) else Color(0xFFEEE6DD))
                        .clickable { state.order = order }
                        .padding(12.dp, 6.dp),
                    color = if (isSelected) Color.White else Color(0xFF17142B),
                )
            }
        }
    }
}

@Composable
private fun ShopRow(product: ShopProduct, count: Int, onFavorite: () -> Unit, onAdd: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(16.dp, 4.dp)) {
        Row(Modifier.padding(12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp)
                    .clip(CircleShape)
                    .background(if (product.isFavorite) Color(0xFFF2452F) else Color.LightGray)
                    .clickable(onClick = onFavorite),
                Alignment.Center,
            ) {
                Text(product.name.takeLast(2).trim(), color = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    product.name,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    (listOf(shopPrice(product.cents)) + product.tags).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(onAdd) { Text(if (count == 0) "Add" else "$count in cart") }
        }
    }
}

@Composable
private fun ShopFooter(state: ShopState) {
    val pieces = state.cart.values.sum()
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (pieces == 0) "Your cart is empty" else "$pieces pieces, ${shopPrice(state.total)}",
            Modifier.weight(1f),
        )
        Button({ state.cart = emptyMap() }, enabled = pieces > 0) { Text("Empty") }
    }
}
