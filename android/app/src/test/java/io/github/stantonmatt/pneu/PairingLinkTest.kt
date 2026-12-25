package io.github.stantonmatt.pneu

import android.app.Application
import android.content.Intent
import android.net.Uri
import io.github.stantonmatt.pneu.features.SetupNotifications
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class PairingLinkTest {
    @Test fun installedBuildsStartPairingInsidePneu() {
        val document=DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val schemes=document.getElementsByTagName("data").let {nodes->(0 until nodes.length).map {nodes.item(it).attributes.getNamedItem("android:scheme")?.nodeValue}}
        assertFalse("pneu" in schemes)
        val link=Intent(Intent.ACTION_VIEW,Uri.parse("pneu://pair?v=1"))
        assertNull(link.pairingLink(testBuild=false));assertEquals("pneu://pair?v=1",link.pairingLink(testBuild=true))
        assertNull(Intent(Intent.ACTION_MAIN).pairingLink(testBuild=true))
    }
    @Test fun onlyPneuNoticesCarryActions() {
        val context=RuntimeEnvironment.getApplication()
        val notice=SetupNotifications.pageIntent(context,"device:x",remove="x")
        assertTrue(notice.fromPneuNotice());assertEquals(context.packageName,notice.component?.packageName)
        val info=requireNotNull(context.packageManager.resolveActivity(notice,0)).activityInfo
        assertFalse(info.exported);assertEquals(MainActivity::class.java.name,info.targetActivity)
        assertFalse(Intent(context,MainActivity::class.java).putExtra("remove","x").fromPneuNotice())
    }
}
