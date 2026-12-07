package app.giftiary.domain.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductUrlTest {

    @Test
    fun `web addresses a shop would give are accepted as they are`() {
        listOf(
            "https://example.com",
            "http://example.com",
            "HTTPS://Example.COM/Lamp",
            "https://www.emag.hu/lampa/pd/D1ABC2BBM/",
            "https://shop.example.co.uk/p/lamp?colour=brass&size=small#reviews",
            "https://example.com:8443/cart",
            "https://example.com/search?q=lámpa%20réz",
            "https://xn--bcher-kva.example/",
            "https://bücher.de/",
            "https://árukereső.hu/lampa",
            "https://例え.jp/商品",
            "https://my-shop.store/item",
            "http://192.168.1.20/item",
        ).forEach { assertTrue(it, ProductUrl.isValid(it)) }
    }

    @Test
    fun `text that is not a web address is refused`() {
        listOf(
            "",
            "lamp",
            "example.com",
            "www.example.com/lamp",
            "https://",
            "https:///lamp",
            "https://example",
            "https://.com",
            "https://example..com",
            "https://-example.com",
            "https://example-.com",
            "https://exa mple.com",
            "https://example.com/brass lamp",
            "https://example.com:99999/",
            "https://example.com:/",
            "https://example.com:abc/",
            "https:/example.com",
            "https//example.com",
            " https://example.com",
            "https://example.com\n",
            "https://999.1.1.1/",
            "https://1.2.3/",
        ).forEach { assertFalse(it, ProductUrl.isValid(it)) }
    }

    @Test
    fun `schemes other than http and https are refused, however they are written`() {
        listOf(
            "javascript:alert(1)",
            "JavaScript://example.com/%0Aalert(1)",
            "file:///sdcard/lamp.html",
            "intent://example.com#Intent;scheme=https;end",
            "content://app.giftiary/photo",
            "ftp://example.com/lamp",
            "mailto:shop@example.com",
            "data:text/html,<b>lamp</b>",
            "market://details?id=app.giftiary",
            "httpx://example.com",
        ).forEach { assertFalse(it, ProductUrl.isValid(it)) }
    }

    @Test
    fun `an address that hides its real host behind a user name is refused`() {
        assertFalse(ProductUrl.isValid("https://shop.example.com@evil.example/lamp"))
        assertFalse(ProductUrl.isValid("https://user:pass@example.com/"))
    }
}
