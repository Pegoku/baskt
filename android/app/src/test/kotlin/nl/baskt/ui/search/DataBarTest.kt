package nl.baskt.ui.search

import nl.baskt.data.productGtin
import nl.baskt.data.selfScanCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DataBarTest {
    @Test fun elementStrings() {
        assertEquals("010871826539922817261205", dataBarElementString("(01)08718265399228(17)261205"))
        // A weight is fixed length too; a batch number is not, so a separator follows it unless it is last.
        assertEquals("0108718265399228310300050010AB1\u001d17261205", dataBarElementString("(01)08718265399228(3103)000500(10)AB1(17)261205"))
        assertEquals("010871826539922810AB1", dataBarElementString("(01)08718265399228(10)AB1"))
        // DataBar Omnidirectional is just the GTIN.
        assertEquals("0108718265399228", dataBarElementString("08718265399228"))
        assertNull(dataBarElementString("hello"))
        assertNull(dataBarElementString("(01)0871826539922 junk"))
    }

    @Test fun retailCodeOfDataBar() {
        assertEquals("8718265399228", retailCode(FORMAT_GS1_DATABAR, "010871826539922817261205"))
        assertEquals("8718265399228", productGtin("010871826539922817261205"))
        // AH self-scan gets the whole element string first, as Appie sends a weighed label.
        assertEquals(listOf("010871826539922817261205", "8718265399228"), selfScanCodes("010871826539922817261205"))
    }
}
