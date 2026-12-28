package me.link.sdk
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class InstallSequenceTest {
    @Test fun validatesClockSkewAndOrdering() {
        assertFalse(LinkMeInstall.sequence(0, 1, 1))
        assertFalse(LinkMeInstall.sequence(2, 1, 2))
        assertFalse(LinkMeInstall.sequence(1, 300002, 1))
        assertTrue(LinkMeInstall.sequence(1, 300001, 1))
        assertTrue(LinkMeInstall.sequence(100, 120, 130))
    }

    @Test fun excludesSideloadsMissingStoreAndLaterReferrers() {
        val play = "com.android.vending"
        assertFalse(LinkMeInstall.playInstall(null, 1000, 999, 1001))
        assertFalse(LinkMeInstall.playInstall("com.android.shell", 1000, 999, 1001))
        assertFalse(LinkMeInstall.playInstall(play, 1000, 301001, 400000))
        assertFalse(LinkMeInstall.playInstall(play, 400000, 1000, 1001))
        assertTrue(LinkMeInstall.playInstall(play, 1000, 999, 1001))
    }

    @Test fun separatesHostFirstOpenFromPlayFailureAndReusesStableEventIds() {
        val record = JSONObject().put("id","installation").put("opened",1000L)
            .put("event","event-a").put("evidenceEvent","event-b").put("play",JSONObject())
            .put("lifecycle","fresh").put("basis","host").put("sdkVersion","saved-version")
        assertTrue(LinkMeInstall.sendFirstSeparately(record))
        val first = LinkMeInstall.measurementBody(record,"test.app","test-env")
        assertEquals("first_open", first.getString("kind"))
        assertFalse(first.has("receipt"))
        assertEquals("event-a", first.getString("eventId"))
        assertEquals("1970-01-01T00:00:01.000Z", first.getString("occurredAt"))
        record.put("firstSent",true).put("receipt","proof").remove("play")
        assertFalse(LinkMeInstall.sendFirstSeparately(record))
        val restored = JSONObject(record.toString())
        val evidence = LinkMeInstall.measurementBody(restored,"test.app","test-env")
        assertEquals("evidence",evidence.getString("kind"))
        assertEquals("event-b",evidence.getString("eventId"))
        assertEquals("saved-version",evidence.getString("sdkVersion"))
        assertEquals(first.getString("installationId"),evidence.getString("installationId"))
        assertEquals("proof",evidence.getString("receipt"))
        assertFalse(evidence.has("occurredAt"))
        assertFalse(evidence.has("lifecycle"))
    }

    @Test fun unknownRequiresPlayBeforeItsFirstOpenCanBeUpgraded() {
        val record = JSONObject().put("event","first").put("evidenceEvent","second")
            .put("play", JSONObject()).put("lifecycle","unknown")
        assertFalse(LinkMeInstall.sendFirstSeparately(record))
    }
}
