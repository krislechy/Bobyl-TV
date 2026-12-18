package com.bobyl.tv.data

import android.app.Application
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PageCacheTest {
    private val origin = "https://page-cache.example/"

    @Before fun prepareCache() {
        PageCache.configure(60)
        PageCache.clear()
    }

    @After fun resetCache() {
        PageCache.configure(60)
        PageCache.clear()
    }

    @Test fun readsReturnIndependentDocuments() {
        val input = Jsoup.parse("<p>Original</p>", origin)
        PageCache.put(origin, input, PageCache.generation())
        input.selectFirst("p")!!.text("Changed input")
        PageCache.get(origin)!!.selectFirst("p")!!.text("Changed read")
        assertEquals("Original", PageCache.get(origin)!!.selectFirst("p")!!.text())
    }

    @Test fun changingTtlDoesNotWaitForSerializationOrAllowTheOldPageBack() {
        val serializing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val document = object : Document(origin) {
            override fun outerHtml(): String {
                serializing.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                return "<p>Old response</p>"
            }
        }
        val generation = PageCache.generation()
        val executor = Executors.newFixedThreadPool(2)
        try {
            val write = executor.submit { PageCache.put(origin, document, generation) }
            assertTrue(serializing.await(5, TimeUnit.SECONDS))
            executor.submit { PageCache.configure(15) }.get(5, TimeUnit.SECONDS)
            resume.countDown()
            write.get(5, TimeUnit.SECONDS)
            assertNull(PageCache.get(origin))

            PageCache.put(origin, Jsoup.parse("<p>Current response</p>", origin), PageCache.generation())
            assertEquals("Current response", PageCache.get(origin)!!.selectFirst("p")!!.text())
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }
}
