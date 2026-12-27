package com.par9uet.jm.data.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiDomainMigrationTest {
    @Test
    fun saved126DomainsRemainAvailableBeforeNewDefaults() {
        val savedDomains = listOf(
            "https://www.cdnhth.club",
            "https://www.cdnmhwscc.vip/",
            "https://www.jmapiproxyxxx.vip",
            "https://www.cdngwc.net/",
        )
        assertEquals(
            listOf(
                "https://www.cdnhth.club",
                "https://www.cdnmhwscc.vip",
                "https://www.jmapiproxyxxx.vip",
                "https://www.cdngwc.net",
                "https://www.cdnbtd.net",
                "https://www.cdnutc.cc",
                "https://www.cdngwc.club",
            ),
            mergeComicApiDomains(savedDomains),
        )
        assertEquals(CURRENT_COMIC_API_DOMAINS, mergeComicApiDomains(emptyList()))
        assertTrue(
            PREVIOUS_RELEASE_COMIC_API_DOMAINS.containsAll(
                savedDomains.take(3).map { it.trim().removeSuffix("/") },
            ),
        )
        assertTrue("https://www.cdngwc.cc" in PREVIOUS_RELEASE_COMIC_API_DOMAINS)
        assertTrue("https://www.cdnhjk.net" in PREVIOUS_RELEASE_COMIC_API_DOMAINS)
    }

    @Test
    fun automaticRoutingUsesMeasuredOrderBeforeFallbackDomains() {
        val setting = LocalSetting(
            api = "https://www.cdngwc.net",
            apiAutoRoutingEnabled = true,
            apiAutoRouteOrder = listOf("https://www.cdngwc.cc", "https://www.cdngwc.club"),
            apiAutoUnavailableDomains = listOf("https://www.cdngwc.net"),
        )

        val routes = apiDomainsForRouting(setting)

        assertEquals("https://www.cdngwc.cc", routes.first())
        assertEquals("https://www.cdngwc.club", routes[1])
        assertTrue(routes.contains("https://www.cdngwc.net"))
        assertTrue(routes.last() == "https://www.cdngwc.net")
        assertEquals(routes.size, routes.distinct().size)
    }

    @Test
    fun manualRoutingOnlyUsesSelectedDomainsInSelectionOrder() {
        val selected = listOf("https://www.cdngwc.club", "https://www.cdngwc.cc")
        val setting = LocalSetting(
            api = selected.first(),
            apiAutoRoutingEnabled = false,
            apiManualSelectedDomains = selected,
        )

        assertEquals(selected, apiDomainsForRouting(setting))
    }

    @Test
    fun officialDomainsAreAddedFirstAndKeepOldLines() {
        val setting = LocalSetting(
            apiList = listOf("https://www.cdngwc.net", "https://www.cdnhjk.net"),
            api = "https://www.cdngwc.net",
        )

        val updated = setting.withOfficialApiDomains(
            listOf("www.cdnutc.club", "https://www.cdngwc.net", "http://insecure.example", ""),
        )

        assertEquals(
            listOf(
                "https://www.cdnutc.club",
                "https://www.cdngwc.net",
                "https://www.cdnhjk.net",
            ),
            updated.apiList,
        )
        assertEquals("https://www.cdngwc.net", updated.api)
        assertEquals(setting, setting.withOfficialApiDomains(emptyList()))
        assertEquals(
            updated,
            updated.withOfficialApiDomains(listOf("www.cdnutc.club", "https://www.cdngwc.net")),
        )
    }

    @Test
    fun officialSyncRepointsADroppedPrimaryLine() {
        val setting = LocalSetting(
            apiList = listOf("https://www.cdnutc.club", "https://www.cdngwc.net"),
            api = "https://www.cdnutc.club",
            apiAutoRoutingEnabled = true,
        )

        val updated = setting.withOfficialApiDomains(listOf("www.cdnbtd.net", "www.cdngwc.net"))

        assertEquals("https://www.cdnbtd.net", updated.api)
        assertEquals(
            listOf("https://www.cdnbtd.net", "https://www.cdngwc.net", "https://www.cdnutc.club"),
            updated.apiList,
        )
    }

    @Test
    fun officialSyncKeepsAPrimaryThatIsStillOfficial() {
        val setting = LocalSetting(
            apiList = listOf("https://www.cdngwc.net"),
            api = "https://www.cdngwc.net",
            apiAutoRoutingEnabled = true,
        )

        val updated = setting.withOfficialApiDomains(listOf("www.cdnbtd.net", "www.cdngwc.net"))

        assertEquals("https://www.cdngwc.net", updated.api)
    }

    @Test
    fun officialSyncKeepsManualSelection() {
        val setting = LocalSetting(
            apiList = listOf("https://www.cdnutc.club"),
            api = "https://www.cdnutc.club",
            apiAutoRoutingEnabled = false,
            apiManualSelectedDomains = listOf("https://www.cdnutc.club"),
        )

        val updated = setting.withOfficialApiDomains(listOf("www.cdnbtd.net"))

        assertEquals("https://www.cdnutc.club", updated.api)
        assertEquals(listOf("https://www.cdnutc.club"), apiDomainsForRouting(updated))
    }

    @Test
    fun automaticCheckPrefersTheLowestLatencyLine() {
        val setting = LocalSetting(
            api = "https://www.cdngwc.net",
            apiAutoRoutingEnabled = true,
            apiAutoRouteOrder = listOf("https://www.cdngwc.net", "https://www.cdngwc.club"),
        )
        val available = listOf("https://www.cdnhjk.net", "https://www.cdngwc.cc", "https://www.cdngwc.net")

        val updated = setting.withApiCheckResults(
            availableDomains = available,
            unavailableDomains = listOf("https://www.cdngwc.club", "https://unknown.example"),
            preferredDomain = available.first(),
        )

        assertEquals("https://www.cdnhjk.net", updated.api)
        assertEquals(available, updated.apiAutoRouteOrder)
        assertEquals(listOf("https://www.cdngwc.club"), updated.apiAutoUnavailableDomains)
        assertEquals(available, apiDomainsForRouting(updated).take(3))
        assertEquals("https://www.cdngwc.club", apiDomainsForRouting(updated).last())
    }

    @Test
    fun manualCheckKeepsSelectionButOrdersItByLatency() {
        val selected = listOf("https://www.cdngwc.club", "https://www.cdngwc.cc")
        val setting = LocalSetting(
            api = selected.first(),
            apiAutoRoutingEnabled = false,
            apiManualSelectedDomains = selected,
        )
        // cdngwc.cc is faster than cdngwc.club; cdnhjk.net is fastest overall
        // but was not selected, so it must not be used.
        val available = listOf("https://www.cdnhjk.net", "https://www.cdngwc.cc", "https://www.cdngwc.club")

        val updated = setting.withApiCheckResults(available, emptyList(), available.first())

        assertEquals("https://www.cdngwc.cc", updated.api)
        assertEquals(
            listOf("https://www.cdngwc.cc", "https://www.cdngwc.club"),
            updated.apiManualSelectedDomains,
        )
        assertEquals(
            listOf("https://www.cdngwc.cc", "https://www.cdngwc.club"),
            apiDomainsForRouting(updated),
        )
    }

    @Test
    fun failoverSuccessDoesNotDemoteTheFastestLine() {
        val setting = LocalSetting(
            api = "https://www.cdngwc.cc",
            apiAutoRoutingEnabled = true,
            apiAutoRouteOrder = listOf("https://www.cdngwc.cc", "https://www.cdngwc.club"),
        )

        val updated = setting.withSuccessfulApiRoute("https://www.cdngwc.club")

        assertEquals("https://www.cdngwc.cc", updated.api)
        assertEquals(setting.apiAutoRouteOrder, updated.apiAutoRouteOrder)

        // The fastest line is marked down: the line that answered takes over.
        val fastestDown = setting.copy(
            api = "https://www.cdngwc.club",
            apiAutoUnavailableDomains = listOf("https://www.cdngwc.cc"),
        )
        assertEquals("https://www.cdngwc.club", fastestDown.withSuccessfulApiRoute("https://www.cdngwc.club").api)
    }

    @Test
    fun firstSuccessBootstrapsPreferenceBeforeAnyCheck() {
        val setting = LocalSetting(apiAutoRoutingEnabled = true, apiAutoRouteOrder = emptyList())

        val updated = setting.withSuccessfulApiRoute("https://www.cdngwc.club")

        assertEquals("https://www.cdngwc.club", updated.api)
        assertEquals(listOf("https://www.cdngwc.club"), updated.apiAutoRouteOrder)
    }
}
