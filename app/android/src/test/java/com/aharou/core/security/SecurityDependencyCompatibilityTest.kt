package com.aharou.core.security

import com.aharou.core.content.ContentParser
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.security.KeyPairGenerator
import javax.crypto.KeyAgreement

class SecurityDependencyCompatibilityTest {
    @Test fun x25519AgreementUsesLocalBouncyCastleProvider() {
        val provider = BouncyCastleProvider()
        val generator = KeyPairGenerator.getInstance("X25519", provider)
        val alice = generator.generateKeyPair()
        val bob = generator.generateKeyPair()

        val aliceAgreement = KeyAgreement.getInstance("X25519", provider)
        aliceAgreement.init(alice.private)
        aliceAgreement.doPhase(bob.public, true)
        val aliceSecret = aliceAgreement.generateSecret()

        val bobAgreement = KeyAgreement.getInstance("X25519", provider)
        bobAgreement.init(bob.private)
        bobAgreement.doPhase(alice.public, true)
        val bobSecret = bobAgreement.generateSecret()

        assertEquals(32, aliceSecret.size)
        assertEquals(32, bobSecret.size)
        assertArrayEquals(aliceSecret, bobSecret)
    }

    @Test fun jsoupHtmlAndXmlPreserveNamespacesSelectorsAndText() {
        val html = "<article id='content'><h1>中文 &amp; text</h1><p>first <b>bold</b></p>" +
            "<svg xmlns='http://www.w3.org/2000/svg'><title>图形</title></svg></article>"
        val parsedHtml = ContentParser.parse(html.toByteArray(), "UTF-8", "", true)
        val htmlDoc = Jsoup.parse(parsedHtml)
        assertEquals(1, htmlDoc.select("#content > h1").size)
        assertEquals("中文 & text", htmlDoc.select("#content > h1").text())
        assertEquals("first bold", htmlDoc.select("#content > p").text())
        assertEquals("http://www.w3.org/2000/svg", htmlDoc.select("svg").attr("xmlns"))
        assertEquals("图形", htmlDoc.select("svg > title").text())

        val xml = "<Feed xmlns='urn:feed' xmlns:media='urn:media'><Item>" +
            "<media:title>中文 &amp; text</media:title></Item></Feed>"
        val parsedXml = ContentParser.parse(xml.toByteArray(), "UTF-8", "", true, xml = true)
        val xmlDoc = Jsoup.parse(parsedXml, "", Parser.xmlParser())
        assertEquals("Feed", xmlDoc.child(0).tagName())
        assertEquals("urn:feed", xmlDoc.select("Feed").attr("xmlns"))
        assertEquals("urn:media", xmlDoc.select("Feed").attr("xmlns:media"))
        assertEquals(1, xmlDoc.select("Feed > Item > media|title").size)
        assertEquals("media:title", xmlDoc.select("media|title").first()?.tagName())
        assertEquals("中文 & text", xmlDoc.select("Feed > Item > media|title").text())
        assertFalse(parsedXml.contains("<html"))
    }
}
