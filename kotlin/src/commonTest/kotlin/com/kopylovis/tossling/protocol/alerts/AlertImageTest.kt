package com.kopylovis.tossling.protocol.alerts

import com.kopylovis.tossling.protocol.AttachmentLimits
import com.kopylovis.tossling.protocol.network.parseEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlertImageTest {

    private fun event(attachment: String) =
        assertNotNull(parseEvent("""{"id":"k1","time":1800000000,"event":"message","topic":"door","title":"Front door","message":"Someone rang","attachment":$attachment}"""))

    private fun image(attachment: String): AlertImage? = alertImageOf(event = event(attachment = attachment))

    @Test
    fun anImageOnTheServerComesWithItsTypeSizeAndTerm() {
        val alert = assertNotNull(alertOf(event = event("""{"name":"door.jpg","type":"image/jpeg","size":48213,"expires":1800010800,"url":"https://tossling.example.com/file/k1.jpg"}""")))
        assertEquals(AlertImage(url = "https://tossling.example.com/file/k1.jpg", type = "image/jpeg", size = 48213, expires = 1800010800), alert.image)
        assertEquals("", alert.imageFile)
        assertEquals("Someone rang", alert.message)
    }

    @Test
    fun anAddressOfAnotherServerIsKnownByItsName() {
        assertEquals("image/png", image("""{"name":"Chart.PNG","url":"https://charts.example.net/render?id=4"}""")?.type)
        assertEquals("image/webp", image("""{"url":"https://charts.example.net/a/b.webp?w=800"}""")?.type)
        assertNull(image("""{"name":"render","url":"https://charts.example.net/render?file=a.png"}"""))
    }

    @Test
    fun onlyImagesOfKnownTypesAreTaken() {
        assertEquals("image/jpeg", image("""{"type":"IMAGE/JPG; q=1","url":"https://s/file/a"}""")?.type)
        assertNull(image("""{"type":"image/svg+xml","name":"a.svg","url":"https://s/file/a.svg"}"""))
        assertNull(image("""{"type":"text/html","name":"a.png","url":"https://s/file/a.png"}"""))
        assertNull(image("""{"type":"application/pdf","name":"a.pdf","url":"https://s/file/a.pdf"}"""))
        assertNull(image("""{"type":"image/png","url":"file:///data/secret.png"}"""))
        assertNull(image("""{"type":"image/png"}"""))
    }

    @Test
    fun anImageOverTheLimitIsLeftOut() {
        assertNotNull(image("""{"type":"image/png","size":${AttachmentLimits.ALERT_IMAGE},"url":"https://s/file/a.png"}"""))
        assertNull(image("""{"type":"image/png","size":${AttachmentLimits.ALERT_IMAGE + 1},"url":"https://s/file/a.png"}"""))
    }

    @Test
    fun theTermIsOverAtItsSecond() {
        val image = AlertImage(url = "https://s/file/a.png", type = "image/png", expires = 100)
        assertFalse(image.isExpired(nowSeconds = 99))
        assertTrue(image.isExpired(nowSeconds = 100))
        assertFalse(image.copy(expires = null).isExpired(nowSeconds = Long.MAX_VALUE))
    }

    @Test
    fun alertsSavedBeforeImagesAreReadAsBefore() {
        val saved = """[{"id":"a1","topic":"backend","title":"Deployed","message":"2.14.0","priority":3,"tags":[],"isMarkdown":false,"time":1800000000,"isRead":true}]"""
        assertEquals(listOf(Alert(id = "a1", topic = "backend", title = "Deployed", message = "2.14.0", time = 1800000000, isRead = true)), decodeAlerts(text = saved))
    }

    @Test
    fun aSavedAlertKeepsItsImage() {
        val alerts = listOf(
            Alert(id = "a1", topic = "door", title = "", message = "", time = 1, image = AlertImage(url = "https://s/file/a.png", type = "image/png", expires = 100)),
            Alert(id = "a2", topic = "door", title = "", message = "", time = 1, imageFile = "/data/a2.webp"),
        )
        assertEquals(alerts, decodeAlerts(text = encodeAlerts(alerts = alerts)))
    }
}
