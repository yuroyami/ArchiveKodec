package io.github.yuroyami.archivekodec.codec.lzma

import io.github.yuroyami.archivekodec.Codecs
import io.github.yuroyami.archivekodec.Feature
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * The RISC-V branch filter against xz 5.6.3: streams `xz --riscv` and `xz --riscv=start=4096`
 * wrote (`--lzma2=preset=6`) from [riscVSample] decode to it, and our encoder round-trips.
 */
@OptIn(ExperimentalEncodingApi::class)
class XzRiscVTest {
    @Feature("xz", "riscv-filter")
    @Test
    fun readsWhatXzWrote() {
        assertContentEquals(riscVSample(), Codecs.XZ.decompress(Base64.decode(PLAIN)))
        assertContentEquals(riscVSample(), Codecs.XZ.decompress(Base64.decode(START_4096)))
    }

    @Test
    fun encodeThenDecodeIsTheIdentity() {
        val random = Random(11)
        for (start in listOf(0, 2, 4096, 0x7FFF_FFFE)) for (size in listOf(0, 7, 8, 9, 100, 4099)) {
            val data = random.nextBytes(size)
            for (i in 0 until size - 8 step 6) data[i] = (if (i % 12 == 0) 0xEF else 0x17).toByte()
            val filtered = data.copyOf().also { Bcj.riscVEncode(it, start) }
            assertContentEquals(data, filtered.also { Bcj.riscVDecode(it, start) }, "start $start, size $size")
        }
    }

    @Test
    fun ourStreamsRoundTrip() {
        val data = riscVSample()
        for (filter in listOf(XzFilter.Branch(BranchArchitecture.RISC_V), XzFilter.Branch(BranchArchitecture.RISC_V, 4096))) {
            val stream = Codecs.XZ.compress(data, LzmaOptions { level = 6; filters = listOf(filter) })
            assertContentEquals(data, Codecs.XZ.decompress(stream))
        }
    }

    /** RISC-V-like sample: JAL x1, AUIPC pairs and plain words from a fixed LCG, 2 KiB. */
    private fun riscVSample(): ByteArray {
        var s = 0x2545F491L
        fun next(): Int { s = (s * 6364136223846793005L + 1442695040888963407L); return (s ushr 33).toInt() }
        val d = ByteArray(2048)
        var i = 0
        while (i + 8 <= d.size) {
            when (next() and 3) {
                0 -> { val w = (next() and 0xFFFFF000.toInt()) or (1 shl 7) or 0x6F; for (k in 0 until 4) d[i + k] = (w ushr (8 * k)).toByte(); i += 4 }
                1 -> { val rd = 1 + (next() and 15); val a = (next() and 0xFFFFF000.toInt()) or (rd shl 7) or 0x17
                       val b = (next() and 0xFFF00000.toInt()) or (rd shl 15) or (rd shl 7) or 0x67
                       for (k in 0 until 4) { d[i + k] = (a ushr (8 * k)).toByte(); d[i + 4 + k] = (b ushr (8 * k)).toByte() }; i += 8 }
                else -> { val w = next() or 3; for (k in 0 until 4) d[i + k] = (w ushr (8 * k)).toByte(); i += 4 }
            }
        }
        return d
    }

    private companion object {
        const val PLAIN =
            "/Td6WFoAAATm1rRGBMHODoAQCwAhARYAAAAAAPnOT4bgB/8HRl0AC51EsZIAEHZtyEjuNUNJmx+46lF5qeO/i+EHAu6Lvxv6" +
            "yLFxTIuyp4Q2pH+2f0asOPQdeMQdrVulmBS8bYXB4SucQRJUwp2JrcwIegXguf/kpVd42ADNdiQK9/9NvzfqFbdC6bseyitR" +
            "lqyLX/UPqVoW8ucMW2T5s7xNnN9pSFBLXAIUEgVAp0ryBbjOlCRyA6i6y/xxa8NrnVpmlqK+3Fj9qT9qfD/MQ1j9Ys6qcIqQ" +
            "rx3HLlfLTLzd9Z2LheijiM9pllu6nI2p8ybx890d9LM57za63Z7TrVv4QkNzWMrWnGiY62y3SgsOcIcJhcEsl3+gONP0d90n" +
            "kIrInYcAVBXfK8g3iuLIYUAPe7dB84NWObt6bNo18uw86shhV1G1yUycDV150KINv7/f+cAUP9vbRUm3waYQfPXIkuYyjosa" +
            "ZOLOQxMoZY8jef2BGhZzJgqoIZ7ZyeA6YwWatAb6eSLPDXi6UA68SupKIVveyQhE794aU26rmCtOmFcUnxQlpYdV5j7r8bDQ" +
            "0T+b4dJ/mAPrB9dgxuoMmAG5yJbR4kt19Ql0ZYXdUeMS4KyqhzGlc1eKCULF6xY5m2xX9PG7iMma72FPW4UUGvCZ8ejHZy/2" +
            "eoYL6bilb7eTaTR7v1LP72eqqWu2FFkPs3PJdHIJeZApPUvIc6XgRS58lEjsNA6XnMx/0xB0sX3p2vqdMDhQe1ZEd2mmZzFB" +
            "MPdQ2d3q5aqDJxOKU7zDexH3WcqLFJ5AjgT5HRN+6NA44pcKqZ35o8HNEH2n0m5k1bLyVjB+rIxPgDQrzqoodE2qSJ6T6RLV" +
            "TAYs6r+INsNC8Di+j1P0zNNFVJpLQOGMjXKN4zOXm/oig+EBh4PTesB94e4mtzNTCzJg/mybsYCA1/reVYqGvcANAG1YRvS+" +
            "Gzw+c868Dnk01gHmWTDTtERnAOqrTzLLrK+p4c33XO704091Oj9Cnggdu92Oyqqi+/t1eHEp+0SdmDWY/Hwp91B+6OXJRdQk" +
            "2B/xBCEdvqZL0o60J/kAf9BkN7iPh/bsrmNT7Qp39naYc1DS1J1XbPrX6noMwJHTlc9Y+7EAK1/LPgLS1EPD5S8JfZHv7IAG" +
            "5Y8m2ql3MlcB+9ZPdkS+3Xcylj6RMC/BEI7ZmNzcP6jlofrUNxxBMv8PznJ01fXYcUmJ6/17K7ueYLvwGFgU6rED8uKzEUe0" +
            "pZBuwFWHwJuti7MpVuinkiEgVVJIdj2CwsEMYqx+DcvBybLTQV6LcjZt1JRvO6F4erqbWhabG05xf+GxYiiaOaNeNje9hkP4" +
            "ms6cP++VvmWuh58sSrzCbtkZna6KlXu/azYk4CB3WY5vDr75x8AeeqLet/8JHgVavrsApNVWtv0uQDTUYtWvnAeYyHNOqKHW" +
            "Ws3Jg3DzPz7IMsKPyGMXszAEZ7ccsDADSIrCp8bvXivkK1gJqqPSNOg88QuBpQAINFKoKT4Hc7tMh8mDj/TaAGRUQGBPzoxQ" +
            "o+juScakZfF0fNpr+OUNSz/wkOoimNjs7/B9CoZKp2oApm1RLs+HIO9vjI56DqrBLKykyAoS9MntNUod15sVke+VNL9T8TTU" +
            "Br8gj5rjEkf98XqrRN/+HBkrU+4bOv+lKAUZk0Nc/2dk54MfFLTN3SN45peFSkS2hC78U7wo+eZZkgwF7HvPL9vkO3MUZKNP" +
            "9fYeLnO5XXum6F3XUy0kKLnPeris1IY7yUqnn9xd1Joavhf67bFQdfQsKpHiJmJC+p2QtNrqHTNiWooaGQ2P50YtTbTbaxmA" +
            "B3grGDgRkZRpeJ5p2OzNo0DsXLfD2/h9RqINr7Z+ODxLtLtuDuZiUhZXWnxnU+rPxhZ7o+USzqGanSPxPRRIYiptDg8z2Lra" +
            "zouLdhU4IeugJGEG8evxqtGlLOKo2gpcxems6s9TsNtM21Gwi5B5+QBrm4wvZ6Sr8cC/IOWTvHVjy+jhK/eH3no7v9KXD2vS" +
            "Ipg/COimZ1Daztbgg9TkADpk6f+tKTjkf/mbOuX1G48NmmDUcjzvtW0FGpTUbsehX7+6RtkHFnI5C8l02teJh7CRXE7o8dnd" +
            "BhQ2xXpLa70/j36NVhXV0odcpu8lv05h4k29yjhtKNcVLENuy/vC0fLTZJSg3rSxlokEzW7n54soxvR0KsBACBglSlN/7HaU" +
            "PAuQ2jyNcEr/IO7larUOeUdz/q5nU8jBdkx6mgSIriaaps1uC2jF4hKq1pizNByT/kAPdC57ILzh5yTNnC66B3Xy4kfI3mJz" +
            "9R1MKxBZ4qOJX+vosGXg/Mp4lFHx1N82nPxovFX4w+gJFLlQRAEuXnMsqgAXiwUqVySUAKUv8NI9qn/2fkEPNMincl0H3x99" +
            "1SfXyYqgQZehf37He+X7pketY2IpHTeM00eehSHTOqgWb4RaMw+PYd3U0uUcpd/X4THVkeUTRTaTRPM9TnG6+PlmublJVtsg" +
            "C/ba1Z9cJves8BVBk2bNLNWVezIOJGvD9QAAAAAAAACgOOp42XPpqAAB6g6AEAAAE0fFOrHEZ/sCAAAAAARZWg=="

        const val START_4096 =
            "/Td6WFoAAATm1rRGBcHODoAQCwQAEAAAIQEWAAAAAAC97IcX4Af/B0ZdAAudRLGSABCZc8hI7i2RWv1bVMX9i0r/5BPAqRln" +
            "VRHBNJNVmXh1l+hDPF90L2LgrJXzbm1zEzq1ExjytVv5L2Wl/Y0yzH7iga/sa/mUxxZ5ClcvIdAbAxiAeAHLVF8cGyv3yX7O" +
            "e+IVkgQ83v/iHLlVGDyiQK/61rqb7jMYr6EdZniCfmueBMBanIUHzWLBC/eCAES+h+pZxwo95G9+gY+VfP/poC2/3vs82j/x" +
            "rOY/zxupPZZbsv+DMCV3hFHSmUXAdOLqwYlITkj9CkSXipFzD0PVZtJpL2qPe6cIlZPT9URzfRBzsQ7fKiMTWl1yhIhOOcpe" +
            "x9mzFqBpIIvbN4a6fMGAy/8MTDLnpAyi4h3143jsgZHzR+2SWAg6cyAbfmseGgXxsELZd97VlKREI+s6/aleHQZMKKG11eTJ" +
            "Buegvr7Z6eN7mlMIhY6Ilm5wyRodGPHzI/8i5RrkHOVgefbuQRU3iHc9TwKzdqULL76EyY4PUVK4T24hA2Mupk1zhfTEcz0u" +
            "HdMUXpAADfgBRcm/7Yjew1rhIhn1wvTvNg9s8507j1iNNUcRzOsUWat9SEDYSznBG99l6lkBlsYuVXYLZC00FHD12jN/HGUJ" +
            "iEhQxn+TeW7ydlpcGiTPtk/EiVYAF3ZSIylihL8q/gl34rBwI30vTI/wK6jyNDpPg0zwtw7V4xRH7eRfMdKFPIvUMIFiLpVU" +
            "n2QMOipA+BgUDN+bIMv1jpxMUBLvnmXhnu0xYRmjcutzfb0KRluh/mzqhn4I7KESzBhFZMv2ngF+aIZUinBstf1jm0xdQ+1+" +
            "s0Cukke87Ouw+b2HEMdQczf4FlfX63qoihhObxmcHEd7XlV3PBmgIz6zPQBfNrwSyVWpWQ29hrL05ffW7611rUWItjia9kdP" +
            "vin2pD3btMCzU6RaZwDDw+stWR6Q492mDKWdggDfpiGoZX+MDxrkcdun6MVntqzZ4orBthw5bpQxGesE9OfjpnAX0tul5agA" +
            "sI38PuSK7g1cpV6MfsqP8j4KdkmcGUvRK+RDhNWDMNSvL5TPovZfdG24XdcoM9APb4kz9giBwFOoPCDd1JxhQMuF+5qXRwnU" +
            "vNHg7znoHFVZ9e4S5D03nmbd52gJ54zSIoUa/2WOL4weQlYx+BHFF6XIrjiGaKFqxk5JEBc/LDHq9TesHWmLyjVapFj6N2hu" +
            "k7sPqWNRzrblhR8HYwkwPSqvR1h3a58ezFfNR0JEtiIGVI9x77qYC7q43exUUTMHMzM+34FqG/axAm3ulOVFfIRMcFn6XviY" +
            "sISe5IVZUmC/P8GIyX+YE02VU//sqWbcxyC/8nwX+nNdd87ik2QVs2h/YhHHoIIPyeSd/8xUjQ7BfwmKZYU9JPVWVaSm4YQi" +
            "QgIxlXm0yheAegWXfBW8KzRcN5jb/Hs/jKgm3kIt4oZUtA8csSKT1ZDR4yHvbYsrFJ7XW8z9ERE7iDeQ/H4/1ZmCl8poSiG7" +
            "btui6m/HBFx0okNy9KuZV7HqCJhmjUzKU6blcEpsXeHqFIhLJGW4sUC4DO+aM0lNi9kjo2B3goN6QpbAmRV9DS6CFj6UUbo5" +
            "debQ/ZPMsfYBmlFShsCECrYUsywf6LSdtawLfBOeydF6nl+FhWE2SiM7xlQPwBWfnVLD3tRdRTV9AqJ82huhCXHZNsdhWwIt" +
            "L3ONOzOCtSVymHzmosV9WJLDgXeUjsrBllPJAvB9g+3/Wa9XQEryor0cLVmanz90YUyxHSbDGhohCs7MyA5+QZo6zmCt/ZX5" +
            "c+6zk6I8Hy0cP4STA5PxfTFptHAJ7D6uMNp8Z7TsfCX5qFXGv9D7v4zzMhWj72cyq9Ze1IfjveJoxK/YSz6ZadlP64lAw09Z" +
            "srG0zipSmCJ09OmZFvZSnwnmdQCL+kRk08Vdqs3bvZuAuOXRsNfTqhuwmoxH83SOjqEI9YjIF0gKkEZqDD64pfQf5Y08owAs" +
            "s9g0r+eR8pz8mW23yNjiQx9bcz/ET/iaRt3mWzjgfAIpRMZHLEptDbvTxaefaoMDKjCGWri0K8bjqMgpd6HLIhQsOBURnysI" +
            "QwrtzkrGzpm2G3kXCZLonbTBMvVE2+9N4BXJOQdGQvuWxRVSNi/hPhyVAMXcrzd2n4A6TK3S8hpk79jVFu7xXC0GRXuAheqU" +
            "xKqmNAMi2a6+WvhgeFblqXL1vEsexHK1m1VwUSes5q375Kb61B/wVKz27DAR+AbN9DdUTaNRAOPCE1vBQ13jLUPP1VNu50HP" +
            "sP9Y4+AJvWj5SYbTlEyTrLvcVYrSfWvu8K2kjqmjWwrvSSY7R6+UxfOwfDUvYKcwEwg19qnnB0YkZ62vAEKJVXItapTeT27z" +
            "s8qZrMq9sVqstkHswgYXosK4Ne8YesBmHg6vSo0c9pumkHHnWwHrSwP4AFHJsO3fyIGBDBdPeR3MH+e/7HJNxc/RuG5MQi35" +
            "PdkHkrfb17+OJG3iWqidxmu8wlZEtPKysdns3kwAAAAAAAAAoDjqeNlz6agAAe4OgBAAAAUFVKGxxGf7AgAAAAAEWVo="
    }
}
