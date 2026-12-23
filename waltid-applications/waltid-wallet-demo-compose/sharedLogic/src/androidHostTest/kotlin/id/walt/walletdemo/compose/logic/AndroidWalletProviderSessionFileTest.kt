package id.walt.walletdemo.compose.logic

import android.util.AtomicFile
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidWalletProviderSessionFileTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun failedFirstCommitDoesNotReportSuccess() {
        val destination = temporary.newFolder("session")
        destination.resolve("blocks-replacement").writeText("fixture")

        assertFailsWith<IOException> {
            AtomicFile(destination).commitWalletProviderSession(byteArrayOf(1))
        }
    }

    @Test fun failedReplacementKeepsThePreviousSession() {
        val destination = temporary.root.resolve("session")
        val file = AtomicFile(destination)
        val previous = byteArrayOf(1)
        file.commitWalletProviderSession(previous)

        val failedCommit = object : AtomicFile(destination) {
            override fun finishWrite(stream: FileOutputStream) = failWrite(stream)
        }
        assertFailsWith<IllegalStateException> { failedCommit.commitWalletProviderSession(byteArrayOf(2)) }
        assertContentEquals(previous, file.readFully())
    }
}
