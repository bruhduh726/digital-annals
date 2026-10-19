package cz.inknotes.pdf

import com.tom_roush.pdfbox.io.RandomAccessBuffer
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationTextMarkup
import cz.inknotes.model.InkBrush
import cz.inknotes.model.InkStroke
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PdfImageTest {

    private fun image(x: Float, y: Float, w: Float, h: Float, jpeg: ByteArray = JPEG1, rotation: Float = 0f) =
        PdfImage.PlacedImage(x, y, w, h, rotation, jpeg)

    private fun stroke(k: Int) = InkStroke(
        brush = InkBrush(InkBrush.PRESSURE_PEN, "#FF1E4FD8", 1.5f, 0.02f),
        x = listOf(50f + k, 80f + k, 120f + k), y = listOf(100f, 110f + k, 105f), t = listOf(0L, 8L, 16L),
        p = listOf(0.2f, 0.5f, 0.9f),
    )

    private fun pageStroke(k: Int): PdfInk.PageStroke {
        val s = stroke(k)
        val outline = FloatArray(s.size * 4)
        for (i in 0 until s.size) {
            outline[2 * i] = s.x[i]; outline[2 * i + 1] = s.y[i] - 1
            val j = s.size * 2 - 1 - i
            outline[2 * j] = s.x[i]; outline[2 * j + 1] = s.y[i] + 1
        }
        return PdfInk.PageStroke(s, listOf(outline))
    }

    private fun notebook() = NotebookFactory.create(NotebookFactory.Spec(pages = 2))

    private fun saveIncremental(bytes: ByteArray, edit: (PDDocument) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        PDDocument.load(bytes).use { doc ->
            edit(doc)
            PdfSave.incremental(doc, RandomAccessBuffer(bytes), bytes.size.toLong(), out)
        }
        return out.toByteArray()
    }

    private fun strictlyValid(bytes: ByteArray) {
        val parser = PDFParser(RandomAccessBuffer(bytes))
        parser.isLenient = false
        parser.parse()
        parser.pdDocument.close()
    }

    @Test
    fun roundTripsPositionSizeAndExactBytes() {
        val img = image(10f, 20f, 100f, 50f)
        val v1 = saveIncremental(notebook()) { PdfImage.write(it, 0, listOf(img)) }
        strictlyValid(v1)
        PDDocument.load(v1).use { doc ->
            val read = PdfImage.read(doc, 0)
            assertEquals(1, read.size)
            val r = read.single()
            assertEquals(10f, r.x, 0.01f); assertEquals(20f, r.y, 0.01f)
            assertEquals(100f, r.width, 0.01f); assertEquals(50f, r.height, 0.01f)
            assertArrayEquals(img.jpeg, r.jpeg)
            assertTrue(PdfImage.read(doc, 1).isEmpty())
        }
    }

    @Test
    fun roundTripsRotationAndKeepsCentreFixed() {
        val angle = Math.toRadians(37.0).toFloat()
        val img = image(10f, 20f, 100f, 50f, rotation = angle)
        val v1 = saveIncremental(notebook()) { PdfImage.write(it, 0, listOf(img)) }
        strictlyValid(v1)
        PDDocument.load(v1).use { doc ->
            val r = PdfImage.read(doc, 0).single()
            assertEquals(angle, r.rotation, 1e-4f)
            assertEquals(100f, r.width, 0.01f); assertEquals(50f, r.height, 0.01f)
            // The centre (not the pre-rotation top-left) is what the rotated box's Rect anchors on.
            assertEquals(img.x + img.width / 2f, r.x + r.width / 2f, 0.01f)
            assertEquals(img.y + img.height / 2f, r.y + r.height / 2f, 0.01f)
            assertArrayEquals(img.jpeg, r.jpeg)
        }
    }

    @Test
    fun preservesOrderAndReplacesOnRewrite() {
        val a = image(0f, 0f, 10f, 10f, JPEG1)
        val b = image(50f, 0f, 10f, 10f, JPEG2)
        val v1 = saveIncremental(notebook()) { PdfImage.write(it, 0, listOf(a, b)) }
        val c = image(100f, 100f, 20f, 20f, JPEG3)
        val v2 = saveIncremental(v1) { PdfImage.write(it, 0, listOf(b, c)) }
        strictlyValid(v2)
        PDDocument.load(v2).use { doc ->
            val read = PdfImage.read(doc, 0)
            assertEquals(2, read.size)
            assertArrayEquals(b.jpeg, read[0].jpeg)
            assertArrayEquals(c.jpeg, read[1].jpeg)
        }
    }

    @Test
    fun writingAnEmptyListRemovesThem() {
        val img = image(0f, 0f, 10f, 10f)
        val v1 = saveIncremental(notebook()) { PdfImage.write(it, 0, listOf(img)) }
        val v2 = saveIncremental(v1) { PdfImage.write(it, 0, emptyList()) }
        PDDocument.load(v2).use { assertTrue(PdfImage.read(it, 0).isEmpty()) }
    }

    @Test
    fun otherAnnotationsAndInkSurvive() {
        val v1 = saveIncremental(notebook()) { doc ->
            doc.getPage(0).annotations = mutableListOf(PDAnnotationTextMarkup(PDAnnotationTextMarkup.SUB_TYPE_HIGHLIGHT))
            doc.getPage(0).cosObject.isNeedToBeUpdated = true
            doc.documentCatalog.cosObject.isNeedToBeUpdated = true
            doc.documentCatalog.pages.cosObject.isNeedToBeUpdated = true
        }
        val v2 = saveIncremental(v1) { PdfInk.writeNew(it, 0, listOf(pageStroke(0))) }
        val img = image(5f, 5f, 15f, 15f)
        val v3 = saveIncremental(v2) { PdfImage.write(it, 0, listOf(img)) }
        strictlyValid(v3)
        PDDocument.load(v3).use { doc ->
            val subtypes = doc.getPage(0).annotations.map { it.subtype }.toSet()
            assertEquals(setOf("Highlight", "Ink", "Stamp"), subtypes)
            assertEquals(1, PdfInk.read(doc, 0).size)
            assertEquals(1, PdfImage.read(doc, 0).size)
        }
    }

    private companion object {
        fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }

        // Three small (8x6) but genuinely decodable JPEGs (JPEGFactory parses the header), so
        // tests can tell "different images" apart without needing an image codec in JVM tests.
        val JPEG1 = hex(
            "ffd8ffe000104a46494600010100000100010000ffdb0043000302020302020303030304030304050805050404050a070706080c0a0c0c0b0a0b" +
                "0b0d0e12100d0e110e0b0b1016101113141515150c0f171816141812141514ffdb00430103040405040509050509140d0b0d1414141414141414" +
                "141414141414141414141414141414141414141414141414141414141414141414141414141414141414ffc00011080006000803012200021101" +
                "031101ffc4001f0000010501010101010100000000000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01" +
                "020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a4344" +
                "45464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3" +
                "b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffc4001f010003010101010101" +
                "0101010000000000000102030405060708090a0bffc400b511000201020404030407050404000102770001020311040521310612415107617113" +
                "22328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a63" +
                "6465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8" +
                "c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9faffda000c03010002110311003f00d9f18599d2bc3b0c9ad580bef0d4de" +
                "1e592d34fb4d49d203ba3b999435b4913a2a6cb67411b3ca1049853d194a28aefe1acb30f9d53ab5b1dcd295d6aa738ef7bfc3257bdbaf5bbddb" +
                "3a70b52d08de11775d6117f6e6acae9d9592d169bbb5dbbfffd9",
        )

        val JPEG2 = hex(
            "ffd8ffe000104a46494600010100000100010000ffdb0043000302020302020303030304030304050805050404050a070706080c0a0c0c0b0a0b" +
                "0b0d0e12100d0e110e0b0b1016101113141515150c0f171816141812141514ffdb00430103040405040509050509140d0b0d1414141414141414" +
                "141414141414141414141414141414141414141414141414141414141414141414141414141414141414ffc00011080006000803012200021101" +
                "031101ffc4001f0000010501010101010100000000000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01" +
                "020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a4344" +
                "45464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3" +
                "b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffc4001f010003010101010101" +
                "0101010000000000000102030405060708090a0bffc400b511000201020404030407050404000102770001020311040521310612415107617113" +
                "22328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a63" +
                "6465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8" +
                "c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9faffda000c03010002110311003f00ad0788f51b3f0f784f4db76d3fc2e9" +
                "aa5d4771a7a69da5c57e815905b383f68ff52763b20389b0aed9ce4a928a2bf3bc666f8ca388a94a134a31764b963a2b27dbbb6fe67b19955a99" +
                "463eb50c0c9d38b77b27d5eaff003f92b25a248fffd9",
        )

        val JPEG3 = hex(
            "ffd8ffe000104a46494600010100000100010000ffdb0043000302020302020303030304030304050805050404050a070706080c0a0c0c0b0a0b" +
                "0b0d0e12100d0e110e0b0b1016101113141515150c0f171816141812141514ffdb00430103040405040509050509140d0b0d1414141414141414" +
                "141414141414141414141414141414141414141414141414141414141414141414141414141414141414ffc00011080006000803012200021101" +
                "031101ffc4001f0000010501010101010100000000000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01" +
                "020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a4344" +
                "45464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3" +
                "b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffc4001f010003010101010101" +
                "0101010000000000000102030405060708090a0bffc400b511000201020404030407050404000102770001020311040521310612415107617113" +
                "22328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a63" +
                "6465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8" +
                "c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9faffda000c03010002110311003f00b5e2d9e6f0ce853693e235b0d5ada6" +
                "b6b9bbf274fd3a2b68bf713425f6a1dc222c026447b43e188f29d848a51457d364d4294b0ee5caaedcbcb6934b6f248fce332ccf194e92a91a8e" +
                "eea55bfc9c5afcdfe5b247ffd9",
        )
    }
}
