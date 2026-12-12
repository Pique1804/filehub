package com.filehub.backup

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class OfflineFolderAccountTest {
    @Test fun queuedUpdatesCannotPublishAfterSwitchOrUnpin() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val prefs = Prefs(ctx)
        prefs.server = "https://files.example"
        prefs.user = "one"
        val owner = OfflineFolders.account(ctx)
        val scope = prefs.accountScope()
        val pin = FolderPin("profile-test", "Disk", "Trip", FolderPin.DefaultLimit)
        val path = "Trip/Docs/ticket.pdf"
        val store = ctx.getSharedPreferences(owner, Context.MODE_PRIVATE)
        store.edit().putString("pin:" + pin.id, pin.encode()).commit()
        assertTrue(OfflineFolders.covered(ctx, "Disk", path))
        val destination = Offline.fileFor(ctx, scope, pin.source, path)
        destination.parentFile!!.mkdirs()
        val part = destination.resolveSibling("pending")
        part.writeText("first")
        OfflineFolders.publish(ctx, owner, scope, pin, path, part)
        assertEquals(listOf(pin.source to path), Offline.list(ctx))
        part.writeText("replacement")

        prefs.user = "two"
        assertFalse(OfflineFolders.covered(ctx, "Disk", path))
        assertTrue(Offline.list(ctx).isEmpty())
        assertNull(OfflineFolders.find(ctx, owner, pin.id))
        assertThrows(IOException::class.java) {
            OfflineFolders.publish(ctx, owner, scope, pin, path, part)
        }

        prefs.user = "one"
        store.edit().remove("pin:" + pin.id).commit()
        assertThrows(IOException::class.java) {
            OfflineFolders.publish(ctx, owner, scope, pin, path, part)
        }
        OfflineFolders.record(ctx, owner, pin.copy(checked = 123))
        assertTrue(OfflineFolders.list(ctx, owner).isEmpty())
        assertEquals("first", Offline.localFile(ctx, pin.source, path)?.readText())
        assertTrue(part.isFile)
    }
}
