package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.ZipExtractionEngine
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZipExtractionEngineTest {

  @Test
  fun `extracts valid zip and inspects embedded apk metadata`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

    val tempApk = File(context.cacheDir, "sample.apk")
    ZipOutputStream(FileOutputStream(tempApk)).use { apkZip ->
      apkZip.putNextEntry(ZipEntry("AndroidManifest.xml"))
      apkZip.write("manifest-bytes".toByteArray())
      apkZip.closeEntry()
      apkZip.putNextEntry(ZipEntry("classes.dex"))
      apkZip.write("dex-bytes".toByteArray())
      apkZip.closeEntry()
      apkZip.putNextEntry(ZipEntry("lib/arm64-v8a/libcore.so"))
      apkZip.write("so-bytes".toByteArray())
      apkZip.closeEntry()
    }

    val bundleZip = File(context.cacheDir, "release_bundle.zip")
    ZipOutputStream(FileOutputStream(bundleZip)).use { zos ->
      zos.putNextEntry(ZipEntry("builds/sample.apk"))
      zos.write(tempApk.readBytes())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("README.txt"))
      zos.write("hello".toByteArray())
      zos.closeEntry()
    }

    val result =
      engine.extractArchive(
        sourceUri = Uri.fromFile(bundleZip),
        zipFileName = bundleZip.name,
        maxExtractSizeMb = 50,
        safOutputTreeUri = null,
      )

    assertEquals(2, result.extractedFileCount)
    assertEquals(1, result.apkArtifacts.size)
    assertTrue(result.sha256.length == 64)
    val apk = result.apkArtifacts.first()
    assertEquals("sample.apk", apk.fileName)
    assertTrue(apk.hasManifest)
    assertTrue(apk.hasDex)
    assertEquals(listOf("arm64-v8a"), apk.abis)
  }

  @Test(expected = SecurityException::class)
  fun `blocks zip slip path traversal entries`() = runTest {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val engine = ZipExtractionEngine(context)

    val evilZip = File(context.cacheDir, "evil.zip")
    ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
      zos.putNextEntry(ZipEntry("../escape.txt"))
      zos.write("blocked".toByteArray())
      zos.closeEntry()
    }

    engine.extractArchive(
      sourceUri = Uri.fromFile(evilZip),
      zipFileName = evilZip.name,
      maxExtractSizeMb = 50,
      safOutputTreeUri = null,
    )
  }
}
