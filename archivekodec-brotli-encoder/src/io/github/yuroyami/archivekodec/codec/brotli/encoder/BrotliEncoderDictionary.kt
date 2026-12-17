/*
 * Ported from brotli 1.1.0 (c/enc: dictionary_hash.c, static_dict_lut.h).
 *
 * Copyright 2015 Google Inc. All Rights Reserved.
 * Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software
 * and associated documentation files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use, copy, modify, merge, publish,
 * distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or
 * substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING
 * BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
 * DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package io.github.yuroyami.archivekodec.codec.brotli.encoder

import io.github.yuroyami.archivekodec.codec.brotli.BrotliDictionary
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import kotlin.io.encoding.Base64

/**
 * The encoder's indexes into the RFC 7932 dictionary, as brotli 1.1.0 (MIT) searches it.
 *
 * [hashWords] and [hashLengths] are brotli's `kStaticDictionaryHashWords/Lengths`: for each
 * 14-bit hash of a 4-byte prefix, two slots each naming one dictionary word (length 0: empty),
 * the table qualities 2 to 9 consult. It is data-tuned, so it is stored, raw-DEFLATE packed.
 *
 * [lutBuckets] and [lutWords] are `static_dict_lut.h`, which qualities 10 and 11 search for
 * every dictionary match. They are rebuilt here from the dictionary, the same table entry for
 * entry: every word, its uppercase-first form (words that start with an ASCII lowercase
 * letter) and its uppercase-all form (ASCII words it changes), the first word to give each
 * string kept, bucketed by the 15-bit hash of the first 4 bytes and ordered in each bucket by
 * (transformed, length, index).
 */
internal object BrotliEncoderDictionary {
    private const val SLOTS = 1 shl 15

    // brotli 1.1.0 c/enc/dictionary_hash.c: 32768 little-endian u16 words, then 32768 u8 lengths.
    private val PACKED = arrayOf(
        "tT0FmBzF0i0ju7N7l8tFCRJICIEQLEhw9+DuDsHdgktwCM7DCe76cA3u7u7y8ODOP+3VNrsX+Of7cpmd6Wmpri7rqurPKXKuq4n9e3Ji7v+Twjcz67tzUA19",
        "XH63K0GRa0n0MxZ3D2L7zVJ0Wf7/1IFvd9N3z1hva+Wv2UG/vkhRxbUK+ufXFrz9r2Uv5sbVpR+i/7zFT706jiBjyr/HkHnQoLL9x9qsZ+2s6u2L6H3+//VE",
        "QHjn8t+CVon1+VhnkyN+kv89LLmInJf7tVEHLr/LOXo2+csp2Q+3C4df+N/pJTSmRXuirdDn4OvtyvEN1tgxC7ql/Hsy//0EmipY4+XYxq4L6INl7c+V/54J",
        "lH4hD/fr9rKNUzQOfoA6yr+YXkaGW5i6gPy/QHfLu9AaOT0/TN/vhzt4/7rKcvvJ+lcv/18tq4bTSWX500Bfr42Uexyvg0do3NrR6c2jdFN0Hz5DQujt8v8f",
        "khvo6bLevUDpfWSZrXS/srJWjAqwLucHOLw3/zsnmdmb+cn0oIr18kC6cwBXVkV38Xb9VfButmdZvovhdFurkPDax9M58gfJdG3i5Eu5mNM9yr+jgiVqvNoP",
        "yBbogyCm30N8NJgtgBkb6q8XDrxdnI9wWjpLZKRd8puN+fuZZF07eeUuTobgQrc0VzmmL/mXL+ATnd7vV/7Oo1T+HLIpPrItqN/M/27tlE2CsGqQGfn/Y8hf",
        "eBY6baDUgmWP5i3/3W7xgYL/7UNPxAdggydJWW4luo/T8kg1drxP5TrrpkXg6Tdg3V0DoPOY7M/U8vdxbVK92ejfLUrOr/gi+haUPKEc1f4B+F8v+7RokE9O",
        "LKlm+Lo1K4KzuSKA0R5mFrDCsFfpTej+wHfXBVtZjSYWjX2b9/gAQ1d4rf+1pAmE0rJnm7WE59Dy35mCHiaxMnNy6MwjYTRtC/wdWZab2yvzLJmeHEhiYsjW",
        "5b8L5csDA/V/3WIUXfzbx+n92YJ4YfB833JM+wfHdQteJK+uc+GyHzdYT27Cw8GvC+T/7aznTj0PM9CRDnWYiPugh9FugZmaBg0p//7Iyx9Ge5fz/bz+9gfd",
        "6ioJe3ub8+3R6N+5ftaSyH9BDwentox0C1Y9hlJg6+utcg7uLUvPrEfzIbnMwZur0A8ebN5Kl+PPHpBvZpL9WZKviTH4O9CD9VLIOwbTNbz5Oh486YMWRU9G",
        "V00RwJm9NCz2jeLpSA/xNyCP8/8vqYTP2ApIvqnx+jFrRLvLX8fRFfBWkW9vQINQnd/VMQqM9vC2ZvBgKfWz62n6vAWbIlLDLNbz2cv5GhHhJ1PLcdxg9W8t",
        "dJC+71+WGIcXL+9+1fDtJkvkU5PVorTseVnrkMj7gSVk2HVGDzWU29D+DhwHBmo4JKQTyHJ3le+OoH/9S+v2eCiJ42Hl3z9k/zCZkvpqQish/6RP35Izy7EO",
        "LOfmLP77KN6jiUE6bGb5kLLND/Eylnz/jtWP98p6vin/veZh8vb0YyNRUV+uZlLcrFZdjCufEBzla/L7a7w3a6Lped8Ocdq/BO0awaJd8DjNY+CVOmthXW9E",
        "c5EFnCfn6zoWKu8eaHs2+gefHkLfB2tnFdmfjaivwW/zDzH08LLOBYhZ7X9aeLAtmgf82kiXa7RYl9MbmaGE3aXOTP4RoHU/lTXew2vdm8yHjbxc4kL5a3E0",
        "lVPHD5Xt30t2z+bqARTW0D36O3FngsscFd/OTG8z8CMbezQPl3V/IeGF0SQsZHuEJpXPDkSs+A/JdFKTWUuWy6TE+SXaLt2E9tFzcicZSl2Lz3v8yc7l39HO",
        "Gj64bOsATZPfoFBPc2RbwvS2w9N2YLV4yxKbVNCnYVF5727ypfXdTlhwN7G2H7HKbkZH6/tXyGsVutCIEsB/EGg1nInMiwVVulvO1Vopg86B+EVZbhioDyft",
        "YdAA/c1X+Aj99DS0j1VqKtKJpi1b2Z8oyvqNnpGN6Sd0sjO7Y/Gu+v2ceBbQrzVBvy6UX+2tn82Ar5c8+01QW29ebs2K2VnN1rfb5L6zarwZUrY4B3k1O1j+",
        "voyeWPaJ2a2UNrxIj3nX0uSswPwez8f6Cj2sxKfFIIQr+rwUl1X86yh8F+5pr3pFvthTz8FaeGRZ5tBgi/vpp6PoEnjekO2m/Pb78v9tZMmPs3HaJpGVMJyP",
        "Xoz3C8DyMF3zI3jGtkczUxRqs6eMC/hXEoXYdGQ2/n+Ov0xHOCP6qg2Mmh6v63MH/BY9wnpyguBPdJRHT1K8g4bLPeinNiFwWRQvp8VMO0+D76chr6Bzyjcr",
        "Cp0ZvPmVHF7R2spt49uC6SbRd4wzHknGonXQoeTLXHGYiG5P1y11yL3QcO/NVXQW/dHs5LlgBW9WrtrlnfV5OqcHb5PvqOCt+8r3ncmL9A1nvgRGKNx+E/W1",
        "3m5LJ6aGcou9FKPT3IbP8/r1NqCLD/D7oeR/gT679s6926R1U7dRbo+K2d257PFustdr4mkd6eOwwBfhXZw/PLyfBxPQt+8CfOukllh3E/nQgeg7ss7hFXaa",
        "rSuw43ciZBOl9YV04Wd1v3Yhi/L7mfGz+BhJxaQFJF3QtXGiOcGv12Uf7tR1zczXx9rWfH1o1fBiUN65EI2WNo0zkkVZ7wJryfDLl4Oj3gLPw8t8oXrFf82V",
        "CLscp+Ll//eV/8/Y4z24xehF2mZoXy+COX8hKLds5vw+XVvPnuL/L1H2ZjC2dzLeox9F5n6rFvjUxcc2muxNlHQMrcz29X0Uh2avgNCb/N3fJbVlGtei1ph/",
        "4e/2TNuD6ijSC5/stbQ4PgvNht50xvl42dflrGcbkZnLxTdWP1ubrubU9F6eIWPNf7a8ux+0dhrdMm93/rdCW6Mj8UMSXmPIqxRFYHeEojOQLuDj0evy/ooA",
        "bI6pxMfDyXYRm4q45g/Lxi1kvpcA//guWnZDwY0zdjeQXk0p2l3De1NdajjJ0Q5tyJgHVcj1F4Dv96W7YrFKtkM7J2zPgN0/gQcD+9z8ZT8+kvfbO7zwS6fu",
        "hdDS4NeW1PCTJ+gdDg4cULaX95g+PBH44iyyHIL2Cf9611vLW6JNHThekUMZeywV+zGTkZFQnhe0OIBXW3i0fiiusu9wa6b15mnEpMkZwPv9SWtrGOPFasNj",
        "gcDIt8a70BfLMos4vTlXl12dUj0vB9M8nzXYzjTO3HX0QM/ZmWuNbN/pQtCL5cjbVh3v41eNlIN97u/ZeLHQMbfDvSycHEt7gb5OXcLmWqevbG9pAyr2KiNy",
        "Av4DLWhBc4D+9Sf+FN2E1ve+nRWNBv04Vd/PFmxhs7b07pGE2ZcmyLFn1jdXBL94uuznYYFxrZr1dJ3th9co61mmbPNysquhZek0ZJP0CfKMXgML0E8reNDt",
        "HG7vkRO5BaTUq9rsRz9tE9QSGpiPwxElTDdQv/dCr5E/8DgH8y05PNDGL5G+PE42wsxE9QFxscLCarx2PtzR5KtGtJ3u/9WIycgzkR3QutjzjnB+D5a/D2qD",
        "Th4TGc80LXCtqxzXHVg0Xlf23vKbJb15vYqP8Es6kP9SO0L/yFyP7pD/L0neqJS3dkPdPWjI3v/sQsP4WDaXv+/zajpAjmUoh+FV+E6mxXpwu5Ku0LIP44mh",
        "/F+VpYU0e2AbGvFvPQbknqSf9+w/AUwZp2teKdCP59Oez9rilFElJYF1BMswXXf6Crx9XNNpTBUfD5U7RfdP7bofStbIGaSr+/h2BmeuhFb5e4LzTa+KOj4A",
        "989EYLSMA88lUiXLnRad8acdmJxZ4tmwYD+eAyXhTM9t7Cct8Sq0+B/hFvhlKujCtwB2v5RjuthrZyV0rJE2ybTO22PTKaMG10X5Q18ywHmyidi7oKu1tW6W",
        "DVEJqsbCrreo0a8PsfVqPfprrf7to/lPKU0ACK1FnovhfeB5Vtn/TeUXA9HJ6A9+P8mRxU4Jfr89GlqW+64l31iWuPbIBo5RSQtD9Hg3b0uW+RXN5dT3C/99",
        "tvz1N2JYthSA4q5B3Hb3/IeTUVPEgDZyuSRuLdPeKyx+VrksoFvAaxFXkqXMV7avg+ezgzpO438vsVo51irv7tdtgo7ARo+sBfuxa/DpF86YXwDtMC6/fHo+",
        "+o2v5WfIYWggHgfW9dm5aWk5q3+7t63VKY1gkWwcubEtq3E3+tx7dgU5Pzd4FiI9k0oc/apS9vwT3+w8+bxiFP7e0ReEyXKzOWvzUA3fgXJ0sHfLoxkCOPcJ",
        "f/YX+g/aNtqDs/iblDCL1kl8XDfj39HyEQweGPBuehB9kxFyhPP8U6uGGbGyK9I0ox1BG84+aPXK+TqZ7i2/G5J/3uN9qGOTu7U/8PNkOQmP7QLjvBJdA2lH",
        "diC5RdKlhTPBB4tI65sEodwVsvTg89BRWPgJPE5upDvRpysxfUM6muxJ5stjst59+vcI3re/yQlOfcJ+Ivz+bwrU81Jiy5674V6I+ZIuB55e7i2Id8mnyUrB",
        "Hodl8BWCo1waPF0nE/VqOSibke6cHotd6+wMWNh2b5Al2e6S6yv0Xd4+fkwqv/2hHN98LXjQKGdc15e/r+HfzMekQG4rDMksx1kjfwB9CmjI8pR5rIfbO1fX",
        "dRgZmNm0+rAgjBelE7GQmv3dqDv4kzMCWL+xu6NOLyCblc8mcqOOkfYHW/B5A3w1EoUxYaQLsVJOWYyulZi5X7iteRpDmy3LqV3MLcgTgu4oGaOU133dgnl0",
        "nRqE4Riul8/BR7ePB631W1Cf2yNzeSEZymE/uPL7NODt9x+m7fOvDpLfroAFHQnSOuHpgseU/19c4s9GKfN9mRHtz3R7MJq/y/vf2uCwHzpllpcS1RISN1cO",
        "4NNDfK7e4l4cXB7vsWw1PXqo4m1ID75G9mfbQFtPB9f1OWRf11oVWf/QN31YxfxdXsJqUFnHqWg90QKA3WUerHefQlvH2vid4PN4zw5sAf+j5LhXtfrIdpO3",
        "pDeAZ72Da/A4fFWw1u0J29NY35OXBrQ1ShitMDtbxbztYeimlO3G74CHVH5ta7TjInj+jC4lpPZYzy6Jwu87/LJ+Z4CTyvZ8j+kr6HLkVHJrylaHuoS32vRk",
        "n0gbt3Df/iuS9jFknZa0cpD16wYHPr0B9NalhjYd7Otv5JO2erQ0t2BNIHOic6cA47+donXysCurBrFgAxqe8Ts5DLdBTznvtyth87SEz2uVtPwLovYJzwm+",
        "XwxfHHi6GhW8C3Ke/4E1dFLYrtmCK81Kfub/f8Rrvycs30fq6CSfE8j5fm3BNY4jSoY+NvkELYeHELUX+t8ADk8kdm+2tGRZ0/8TwO8jgmthAv4+ZZyP3feR",
        "LQ6qhMt5zBYDRjM/5yF7WmX6BEd7VSkdl/QCrLMtAuVuJEZfZ7RiR2WNkf3/AW1OmG/PMmCuD5b1bA/qPr8C4oPIt3gmrGJ6u/nfH0F93ySi9Rfa5MFf6nYP",
        "QGvK+91k+0s7su2JVHlt8F5qWEM/sDm9vj/u9GSGHqzp1ckZ4NcswTHtaFZxZPYn8/U0mu8nIq55LoFfqsTq7TGzfKzorjqr/XG4S9pqpqrEuvdQbuHv3M77",
        "F9G8pf51YEtY9KMsLvg2XEdH837M5HprYWZZGeOslcWIbS+81xqDsuLd2oaO/RzeT/Fqi998j1Vdb7WoZXk6tS6xVqVdZXNydA/4H7vWI0vhPXXtr+LW+B8z",
        "Nr+NB5avvub9W4/DpumVuYB8XIk/BxMRw9BJrwz240d6Zvn8OkYLojZv4Uk0fY+g8CrXlW/Ld9LxZ/Z1P+/NmU6fXuGwXrRi9ibR1SpljLGBZ9+gOnUlD8sG",
        "hBkF6a0syiUc7vJgug+dFITzQ+SRNuib2dX6CQ/EOdhVr+s3Z5d9WMfCtfPx2m1anBSvuNkpf3W2NRmHNzOSSEV9V/AYotOsUV7Zjp7mjX8NMea2da9DfAnF",
        "WXM/W/2uo93Qtmjp8tlTPbTIXU7vJTfhj/FP9BbKMji49o8P8kWjvb7VowMzVbb1l677xB718asofjeIzwOu5HFrHN7guz+DoxgeHZvwxhC7LU/IejbUb/tW",
        "zuRGOerh9S3qJe+eLGH6V+Ve29HRGT6RjCIqFv5H/DvwcGn02E6rLTDWHLvRcM9goTkTzHZHb8kMvg8rv3sJQGknq54/KbNA/hlcS5/hvfQMmvhxdim7ovCL",
        "Opwa3bSJjmH2lUq+tDu3zbugncT//u7M5/fk58AMM/+9l602RgR8/9u9Blu/ZqfvUiYtLhAoOY3uy2Zer36SMDTx5LOQ8QH+PQeBEe4iD8LFvDZbC3yYsKgt",
        "cf98oJ4nvB48E9mfil+1wLz/AuA61ILxGUHc/S/1V6u6tumRD+IIPaIuerzz5fF4G691gj6K1LQy7Sz/PkWmydmO4urotJR5ZzNJo92+LA7uP4l+1aeEz2se",
        "jehwys9FNyjL9c/v1c9Htt2P49rRToLx3qcF1uCCEXo2n17YXBPDTMrYuKSdL0uY/1TW9VnZxgLeHJyCH7fGYrLFmHwuqzqj/QXN2kI7/6v8dofIexFvcxYm",
        "eA30a4Wt9Jjy+74qejL9E9+gecFw7UEq7LTzOXg+f3B2mE66aBaSmzSFROOhHG88G8DTJSKxksw7YsVAu/0r+NvK9AXvmfC2etdYreT3zMfvGPQG0/9A+yvh",
        "0536V0JfRXDkIm8+3scwZv50qWfD6xMyJ56A/sk1mJ5HHwTa4A26v3e0kOFOTr6RJR7CLM6RZV05T4/tLvphD3Qnxpvg3G7uzNTfZCJREWuDvHp3xSPddeh4",
        "9XzYyu7rjPXXtFrKhdfhFu8YzznOseg56fEygPvqrgfm8WwasjNegK+eovk7hdf8HRlcUmMWdenuwO2rvAOpoBKjrdZF3Kk7PCHzCZ2R2bQPwde0Jc8fQ+4r",
        "Sw/Kv6HMtsGy7Gwrx32og9vj6QrIZHK4mlyeTyn+rsP/vgz6B/dwFtOjfRGU+IDuERzPH2RJff80cmM0b6VKG9xF1j0eXwren1PZzyY1cTSH0VOct7MhHwC2",
        "j/8SIWsDuN+JrEdY3gSHMxImDyG0QhvzN3gKJOeJ5LygvPRYWdd5HrXtYywAQRq4W0VLy8j4hDXQ/SW+vqr7Os4a2QHJoWjXdDovFh/MojXKHUA51896ibYg",
        "MDdReundvOZZ0ZcWfXqSt3AX6OVGPaCLi9DvpAXSs2eW+Pme9eSMEqadudIUX0KbS5SCUSW/50ej72yJG5+G7IxkKr/F8LZkKBVh8rWHPZ8E5/hXPCgVa605",
        "xZqan0kkqO9runwBeoguZ0GQ8l/rREe4pTNHMFvUT7zekSgH43tL174AvpzfL6x7aEf1TyantjXCY4AlqKRYETvluoF1/bIsu2HGNEzzfE19J3YWxwbq7G/B",
        "lfmcd6JFElv2Ho9Z5M1C6GPwdENdxtjB7w707cgKff808j5pWG3VyU1RutUVxIDnMtu2JOJ0QrlCqxbhFfSefGbvaSjey/XNeRGU2RL0XXk93uiQ+TNb0OUj",
        "cdVaQnIvwdgQXuqRz8NmCGdCp3xdtrOdfrcHCVvjG+gzCboNMphtZqrKlmAMFMvza+L4jpF7K1uWs81XJlpTlh0cGMsqPfLN/tzjyRtlQveJ01vx/6WynU+w",
        "0YW31Lg1e7CGW9LqdblZW33f2Pp1H29/SXSm9S2LOz8Pby7buEjPQT90NcC/B2iCjtP96IWWAn1aG9y/LL9x/Tn7V+6NTE+FzZz9VZ5mO8t386Inyh7eF5Tp",
        "Yvk8zqXzlOWf08tyWZ4l9H1rzXXyOBro1/a2B2cWIX436kNEvOt53hhYtNAkNBHUMblNbPox9fMTRy/CYoOew0tFYLh+Mg1+TmRIBSPo8GjUDNiOaTxf12ey",
        "Y56Fq1fdcoF5ENlW/kdCfsIz4KXR2zgcF7N5ZO3s0iZcugLf30oWRDNaz68nLi8Dthhqa9T3yJbNLunLFe0vKT0RjnbqbWaTqnAdMU3XzgI+PVky207TTYnD",
        "iOW0/j4y5797Y582WG4P6lqJldfwKA6tr9PebVu3hgTny2Q2+0XWtIRV7nZ0Od0dCfwMZYWAzW+KmCXwcadHrxLb5n1ZBbs9K/BsOsri59ndbVzvPyY/gecg",
        "ex7nMhvlA/g0WXZCtO4/kcnv5V6zC7ylIsPOSmCNKJ/nNxzYPaxr+k3OeuHBM2DZoDNH1sYYXX9fjWevBHtrvEX+a9W1nBPbdAP5iGwiPWYuJ8s6/b8xijUs",
        "+8M1RMW0ncpyKBDhITYJ1PEIuiWapazV9T4+HT8p+fyCTj++LOs8M1ivmdizyMbYSMRbkZ/AnKucLgsCPvh3ugHd26pztPz1LjV2yq/xLm3G9GLQZxGjfB73",
        "beV6f5Cvr2rbynokt2yPjsGf4LOjffuB3C7vtpH1spxiL5f330Tm+E2g+TBfJ5h34i9n/XxGGRa2E9E5gU5t8ZZjg60/EBnHhd66VTJ3lYZ0bIt+zY9YzIXw",
        "0enL5ZxVQPvLYTf3oKDq3fRIxQmsfNjmGoFYHpZteiRfn4p+1vfXcdh8asFrKTQtb6v9XaVppzA2MXzN4u3unpsZOeoKff+WnNd3ne8XsPTkj9pYS+/K8S+W",
        "TXmvD408r7Lk/4J3Iu8lS7RNvfZqCec78Jjgcxhvcgth+LpgD2jmyZWcnWVLFRlvfqH/RRuQXaRPPkLLa7xahW6WC3uj+L2G/nreSN13UxVfl+JHrb6ujg+t",
        "7PvtaAXe1vOkC+hKdfzvYOdOxNfn2CViJD4lD+ZPe962nA9Utv8megizXakbvExv6yRzxPRk3uJIb0/cXKe3xOccHdV29n77sqNBlpKzuAlhWbhf7MH+71Ye",
        "PM9HzFfNtYK9JHF/Cef5kz1Ysw96T94gT3t6iBtfWuBvnD4qnH1SPt+q/H1fZMzTyrlhdvoFyvuFdH8XCpafA9m7GstmwiPrD1n/ss5cb2LN3neorxzPo7L8",
        "63g6bMuwe5F32pMuyOp4VAA3xC7BzgDuz8tSdrzvrNY+BOekoO9rVfKsr9HTLG9+8iCePjda9TegNzfLuuYgzCPtPeTnbdgcXebQS5HzbV7C9IBzZb2hUz+u",
        "THyttPpaChP0OJhVFpFxCGUZu9JUyfUmqpnlJoC+aL3oEjITiLJmAeyTz2Fe5YO9WYHRCCdgkU16/yCEnw2Ohvl5i91WFgMwdzKATAJtbBGs6b62110DX0gW",
        "w5vwCHHh8fUGOihdRvod3E7vzv11bS43A6WKjt3Myme6vdXHFbS9LnxdiX6uwL+5rfn/AB/jlT0MrybrbyQxyxHrhbn+G7B3LJ4yPzFfBxzswKKvU4ZUYOT5",
        "0I4blBeETfT5ir3Nd6z2NkS3pC+WfN0vN5KP/QA0Wr77OtCvd4nwelF5COYMzMtpIZzhdZ4k9V1hDRQ7nOOtcvuBNtle1+9ZmM+p69f8kra4E/Mz/VBmC+QS",
        "PtqUPuzEQe6edqHjK/DoULnjrC62x75D27L6SlY/9y/HtZLEtdPL/4/Nm/j3tuo5Ej9a0eZngXfqLK9n2tz/3lr2a402x+busc3tfUf0qp/HweE/WkorS6Jp",
        "NORMNhqRT25x0NJ+fGUN66Hcc0RkjEN4v34jTdnfoSzHSxB+LyCT6ZdlTpuJU3xmT7uCqrxR4lqzBTzfjWAyOwlBeeYeFcX21QLPxKkdRlb9DK2XQg1maq2P",
        "+lcNv1eWHNdCHmP57hW3ur2879TzuyMY+YFovkpdx80ouTqFe9mPTcE5hZelB6ATIrh1aHQeDkYb8G9S4utda9oUyOET96YqXmh9PCc+W7cMz8iYTuJPVrEO",
        "O23rRan7LGM9OTsmlxK2mxaAQ6Ds6k4dT1fi5XrWW5Ef6m4dR8n2z86WXrvCgngn+o3RZYA3C6XPYCY7NduYx95Wa2/gPyr9GAYCD+qTyWTi2zKrrgfI63QZ",
        "FpdSSRdnxJcGavubhHHq+YR5cDPrejd+rayX5ML6slAQxqPpJNrF7e7XB3GVceKTWQZL1EGvwCya7BXe125eeoPyfpDs2/zWGCZhpWVe78HvwmBLw90zMSsg",
        "aE5jNNnCn+vxCmW+kheBVhICM6Num/hZ5/u0nNUvrFEIPsky9m1t0WFzTUTH90Bbvpws21bpbQHM32c5HaP4tQaG0SDLJ1/g00ELC1Tg/vHl+rrNev843UJ/",
        "uw5h+T/db77MmOYrOOSMgT5hfB+y7flQV3LtFveX2uT3FOqH8O0y1lwV2obE9cbUlnDZOaiXJ6589ww9tfzvUE1HquyX02PjU/c1P/tiB49vLUi+Js9WUDqx",
        "F/ku78fbkdzWtxI3T8A5mHnpmNgDlpH+wkArA9JJREGoD///NfR+hLcO5/C5JtgD+0DOudBoVH0CkOHCzMv3LPoknadHq/RzOS9DwPycBPpwUkwuSAu0sQOH",
        "ZSk8MS90nS1PfbGvtcCzEdb33wRKp5hlnGbn8W7TYrWOJve0vfqVn/L8nhxzOr3uH9gfn2pB0zat6KGwBM1veRue30LG/yC4Ah6nfzvfjXLPGXJ+35VWj2lL",
        "bCwRU3418D3g9JGVM9/KUXWxMx3WaasdES25qTPGC/MH8Fc92kOIZzFlZ/NcKteQG7e4Cm+XeS0cg/ezqSg+nF5B1ivn5nPQj6Ot7+9Al5d//7Lm71e0U6ZO",
        "FEXoYfAt1OlVDPniNIRvmdwpM3FOK6b/I77vV0IvyPvgHdHBAcz6Ab8Tgd8m+aNE5Pd+mCo/fKOZ/FfefcU9eXaG+6IVePdhxVpaUte9m1dqPmrns6m6zg1k",
        "Yt0JwP5W+h1W3lVXg75+QRamfelJmO2pPhJbm14fxpLF5Xy8QMdQPzf/GvQZauarJ9efAM96V9CYx1UZibtdAZnkFvI5P1Wb2dD2SZmfwjA6hNbp5agf792V",
        "ka4VJc8VttGnSm1T0DK+ikp4vhLp03VBmejnHmmIws6vvJJGtOQBW/KSFV6PoPURun9Lsd4GzjsEtg9d4xjuifuD1cK3dEWqIsKWitRwVGC/jWntR2BBf7ut",
        "t3/0IP5B5VJfCMD7CX2/FV4M19ARbXJPlTPvau5RaPu87BWoQ9lLsezvklO817c+GhI5aHMiuYssnRsZnVvoInh6MjoA7Qmzq+OYfsBOl6vu0VQO/VrcKc/y",
        "iYmYjJAla2t0L+ijikQ0NqGYT4PxnGO+zvcTseL3ieDmBq6u4ZT7iuPBZMzOm7lW13w00/B1bg+4Q70RvYmif3ZRZiWf2HZx93Q2JvffRZYJzs0mlNmwjRV4",
        "V/o/MEcvt+g5zHkv5v4tfBGdnwrfkIewyHEHuSWzKBzl1PKLyDsX0fd6WX14hsdEOlZfdBIoI07XfYpsAUr4PqwmTubc8t22Vp0ntcDiOnolWmJ5/vdHPpZn",
        "rVqvK+Gapz+y3gSguoOXU2xYYuzHHzljHuvACuZpcHcEViImm81KXl5jS3OvHDU/y0rWxLz+hN8j90eWWS2GopeE1iRLCa/zOyU+9QnILl9XyDMqt5+dZ+gC",
        "cP8O2ZoehG626NYTJTao6yVIA6JeijdkQh81lhjzznhCLaDzVzEvBWO3+JvXyvIzr1rS09fIH6Lvcj6WsuYtp09bv69xrEitrhW4z+ffwXEs4WFkh7eeBuJL",
        "I3hr9ugYfO/FIX8y41lxsvNG+FZehWE+AbYKfwNljI/rvYAP23mE1iArtQWH+/RXnURYjbdKpoyw3u092V5n3Ho2qz75tt2LZWkWMZLPoSecdxflButENucF",
        "8HvStsv2UZRv8cn5d2iy9KdluWB/dca7AF0OQ91mZJYQeI7ZYxHefmIOfTqPQ2NwzMLETukyvzdzZKn7ynU8pGzjWOf748pyt2UsBz3McmC8Rt+1/W7wd+Wb",
        "4XpsfrTnsW1y0j3axocd0b9xbUuOBD272RqVigaey4ENzBf1CvrSGZnIWHl5YN4uTgX/MrGgi0sZbn2pby5FhLVyamIyL4zXrf9pS+GIxSiER/UL3oHxGnUG",
        "K5S8+TORRXoYyVDIq+ulUrO9X9Z8ocE4NLek+TumM2itoo9HY5hdQGUG2O8fz89t5Eo6GdT9jDPi2Sw4X4hCp2ereB7lszSrl9/DrAX/GsHXGuda+ZLoVX6/",
        "YgDu06B5Zf0Pi1xdwfF8ElV3mT/E93hHeZ4NjDp9P7i2h6Ejy3XG/AovAv1e1erZfPh0vZ7OwuPlvThDNMdVOQyrznecnLCI/FI+lv36YYql5EtRw435s8aK",
        "8Sw98OndPVFWJFdH+RRQQ/e6ET+bLkAmTLHPLcz806CDZJvnBecM2n3vM3lPKq9uMhrM6VMWPOagMOboo2CbJpPX6PLbuyPjPCRCSarOTw3llF+1nIP30hNJ",
        "Aej4XIFyIr/9tfh1YwUj/Z1yD8Gclbl/Gu77oG/PSbjMB8ZXy6eJ2ExZ9oL+5bqxrZYfBnFNeIBMl7xMmB/FD0F4HEJXDT4fpmFv7Jy90WOExSyNRovj0Gnc",
        "zLZ/eyBb36k98q6/pLL06rLd30D7Y+jKTAoHT45PD8I7oQloRdwK979sSxJ+1eLtL7Y1jqkS23cpdN2fG16jzhBZ0WprGPmzZUuFPPn69GpdSvdlVqrOh10X",
        "9G8SXpUwP/GtHVxaDMzHfwIyzgnyPdtbM7bCWfDYFvKQyEd0SQ8wYyiyzy4c55VQtpB1oG8tUbrDE3Sg43fMZW7BF1Ef/kxlh9gO5NSW8LF4xTVYyA8ng0yM",
        "zDeZ7ZDACLmvyZW8/tMqxiU8X8ZW8ouGx6nYjvMVDn49ImG+Yxt8zZzufhfy93qZlenayEocH8xVfRVvc3vQcgYtUlbZRek9oO6r8CaV62RDEvb0Hlb51R34",
        "4mA2gJks2BjazHIkCl94Zu2ZA3XKj+ftkS1UZd+63nl+Nh/vcWX9i0vcnDkyRwOxz10vbbMPQn4Yy3PwZLj1R8MCfdikQp64gDxFXUuSyoe/jYO/4XN0x2Oj",
        "j3ahOQm0Xc5HICa5l7K3rW61sz1h5/0uytfYovhe5Mfjb6zBcBu92eJ163kAWmMK5cEJld8xSnExWptJcz3CJUa3hA/cj7L+w3j/r0SzgYxGoevKhMUHbYYf",
        "wSIb47zp8Vyv2j3Q/lNwDUfn/lh8M1hMKh5xYln+m0q6Zay5c8rvmQyxsdPOa21KCD/LOpbPzFlIH1tjOity2nn4etSTfZivRr9AybnBDJ+u77v0HbQvPxLy",
        "qKC3ZfCXuTdnvMxPIDeW9onK/g/JmSfP6+TsFvA7z3kvsoud6a0tOVbE9kCNpwbM8iFOCvpG3HPsZJlwN3JGfC+o74UerqXromskr8wBELpmCKxL5iMcssDs",
        "RceQN9EEzPx3TuB4tg6ejOYI9ua6IM7/hdi5f90taEjnFMV6foWNtfhNFM4hfRh6JDu7jbruIeK8MBYl/yA6u821d4TE37/b1DefAvRiF6eN6aIwWktbXmx/",
        "NkEBlcX5KRyLQRisfcOVL9Q7uh9Lo/74UjQ3tvOMtntiwPq8nufIhfmTLrXFYS/FyWhGMNcTZZm+qcrseQYx/lLL0cGVe8UTyHcW3sDTPhbEL8gRwTPAb6Jq",
        "p+wUfE5bfKcD3ZWeXVnyw38QA3ppFM/MOagHpu3bSetgFr9oicNLT1Gffy3HK+b2ErQnUSf1DutB3vxzyZmRN2ZvdCQ6CK3v62senXgSnegJtH3Ic+AZO+/x",
        "fPIpjyheXa7TSx28ejaycr4LzRkfe6fMrxK6ngcYsSS9gZyH1Rk/q3hzEjujarZSoglfwm9nXlKV51B5Lq0eKHMyNR5rq0l4DumRjHchYdzvYfI1HVvC8SNt",
        "02nv680CfRpWzsvP+dEgJ7a4DqVC9g2dt3RP2fdPqevxC32sRG5Gdp2YXcwj1IEFCn0fhd8ausalNB7dxkvfnro4syove5fuXweeLtubtOvPPSBX0YaPODNQ",
        "R+diJTMsRdi5dGYX9WF5xkVXtN4T9dhsWcnEHF+OhRX1F2pOENxK54XcQI7zdrCOHkwOrZYb+d+rdW230LP+2ZHz4HoM1HRR0IYyHM9fCXPj/7ASgRWcj8Vu",
        "+48kx0iffbx4pK73DcaiuSjzDo+3+Hl+OPqCz9EqxD9P6e02R368zounrn1lXfH96qfQf/Ac+AHdZgrOP2/ys95/DsorLHOE//TMsvy+oK030NKsFH0Et2et",
        "9K1ZoyrGu6/ME1J1fWDZ6PxL5JoSMevKhtNPxxO2c82RGkvfogFYqTOkYHz+u5nJzV3g9F/JDHEq78dIXI/03ZwkPI+M8Xqd6yHbeeXfIn0jbahc3FsH5n5f",
        "/mxt9Joe5wn0VpKjtVvA8nJguVkUSJRj8Z0odg6U4mfCkrwaZpr+9mU72/Hyy9M8FOMbrEvtVz+NNwdPV3JkB8gbd9XvDjK1gDFeBL5jZ44w62AW0Fn2l6cc",
        "vip/D5L7f0+1TQlP9kra/O3IyHenkAVBf1+w+OUS9Bfwa+9MyEiwxH6B/q1NFyF+TnwT+3qcNf6+eq/2PdrKfjEZz6rX1KJe3O6NUdz6BptMgNsLK6jMO+7I",
        "TvQ8mbl+a3KHhyEh3e58/mxm4H3ELpUB8Xa8gdenFWV2mrv5qQrTtpCfZtTjHR4ts6BDZ1jsr/Ch2qdN6axOYNzmx8SeD6B5Sg3NPOknyyzA8uhmtg34ejfm",
        "gr6PfnR0Os1lJd4lPdTnH7bmZIQ3Q9NI2NgZNf3zFF+XX7q2l5/IarTaw3oROiG9R+6e7CuzC4wE/bgZX4O6yUr0M0ALLUrtPZkKfC3wdMXgl40IrJ5ItyLq",
        "VKAMDw6vJDLMzmboQA7qKLQCi86S7y4Krtl58N0W7IbRm/n//eWO5ytcJ7zPWiOHB3dDY9dO2Qi+G/Ik/2ZF3M/jubvpEyGeyZQUHK/vVkH3ou/hefDibI2V",
        "pkhW/Y335QF6f64g9cc/5Pt2P7YhU/1Dn+Uhwf7sGqSx01ARmbgsfkFbxX4ial/rnLw/Hp3YdHwWyT1mRyyyegRtkmrrEcvBFjvHr1+bNKM7NTmVRwVHdwtR",
        "diOYj+X4Sv10PYkzCF2Tt0ttLQsqXt/4bhKGUzCGnPH/j9PVgDa2EDrB5qv/1DcdvaHhty6+Dg+lFySX/mv6V0+vldN59f0qFb1YwZm/l4PzKbyqn+Vr7UEK",
        "4zBFzmHo33okYefSEHUeQNn2oy39mtYmzC+O7Yk1o31dEt/gxMTBDIFql2739H3MziacEz2OtyA/EJU/iNka7gdr5+FK6E1PvsQ7gNNeHSkInBfNuVRWZamp",
        "nqe5A7hu59eahe7VEjO/w2o11t2ViJ8np0S+utH5vXkPZIbHgO51dA/PU2E5TG0fvAloLfBLRXEtZJXxMzspm8SdUfizjGiv0yOnMI/lr8kg8oDX6h7Bsj+C",
        "Plxfaj1nkRHaliNi2txdIrUqWnnysqw98bMiVax/df70pdEX6EXST84Ty228aLRVIcu7eUmHkm+sE2DUNZ0H29XQPHyd7a20ctwdO6OYPz+PGE3dzgM+gP4m",
        "898idHp6Nb2lAlKj2qber1Djf2VnoWdn310CaMTR0FOkTRy6hYyrlD+EFfNxcpgudQgantl87MC2xwJ7ODNpHR83DerKjUfvzFNwDpKwvd+JL+D/zwA9iXVG",
        "fi7f9bjmPogCOCxcwvsqT0Ya5q2D2wN4v5ju1a7o3Igu+2gAxqe1BY93A2vxUDo+WHYmnuuA2yXwG6iGTiP2yfK7lFL6UWQn/mzeQEbCJ6wZVeeQs9iCdVvg",
        "4+5OXYe2xN+Z0AFoHfxo8N1LZE896hlpAXrF8r2s6pX/OBxhx84MS+elvfmcHYVEjpObglnftb1XtrVFRf8H0BnQkwmT/l5suQLus0qs45wIrLKk30x+o35e",
        "0SJCY6+RMQeWPlX+OlXEU2HmE+2uQwknyqIwQ8vdxBiYvB5b0L8CRUdbPMnNUXSvMxOTskHar/kOtD1hWYBi51d9XWFjHFch17yLM2u8htcMAruq2mLAaCAR",
        "WSq3xaMAjGEOPnOOygj8frDtE8k7kpf+SN+lr+u1rE50fg2dDXQBk4VvJxmpxq4v25TXmTdxdVHlK69yNIyJYua++rT6Hbx3JnP6LxX+J+4ZDn5usA2ds00e",
        "Q4c753A51gB8VmpwVfhOT0d/9Oodjo7ImZ2S60/Y5FwV+3cj8SvYPjNgaauGkwG9FbGsW0N//h7pTnYs9hj0EHkYL1eOQXjKJF7Pv6qofRaO90+TD6B9ll6P",
        "d9ffKKlwbn2mr3stzFvsbcbXBm9Zq/Lt1GgsZXL+1joeXkotYORsD/NQtGOFLPgx/SmKSSw+6yhd9xborWg9bE9nIuqfuJ7qh1qe0KVGgeHpReokkXHJPZoe",
        "bA6+/yw3fKL6mh6tWyEjvZkL3UyQr6exyq9wZQseqM5hOknSvf+1gXd/S9oipWE5GtW5F8lAMBa1rzYn9IcB98InaDHHflMjy0ZxZ28Sstj+D8DmXme2Z+Bj",
        "XIYe0BLG/T082UrX+12PbCXPJiI/7G89sswNYhYBdEg6iI6h7GSQafHu6GN8GD2Zy4rfS5ickLv8za3nc2ekH9KYfakzsz3FW9oeZdnZqdiz+jYRv+5y6vBz",
        "B5xKRYaTkORzkO5vKEfTT21QxfUSYRMWF/Oof8g6yfuQ8v3bvMwgcmVJVQZyeJyHle+98NuatYT+HtaMdRIWU/cdWRXbVl7/Gm75fHG9SHr57pmFsnHdwFdO",
        "XwCnR5Mm/Qt9QQ+Rzy5vS/+CWW/ZnMyi69wrArdh/9L5AZfgYWhHjVfTkSHZPc6s7wV2EA4E/gDcisZ/NSro9iRLFnsE7ZbvRXrZlt2S6w0mK0g49ePjtSsc",
        "FIGB8bZRGcqnwSw6KpSdYTX+7HcPanejd6nJjbKwtS+/VyakEhYlJbD7h9hp4NHxX9TWPP1ijfDPKYqFd8Xx7wNecCUep4qOU7RfS99TEd+q/MR/7SHOHdjG",
        "mj8nnwX5WewWQILTmnU8MxFZSc+h/w7eqzNt/8jmipQQJ6idBWjuoB62vYvix6RaXmJeos/RmAR5l84fZM7nZjM4GO0BaMsLGlKHE+VDcVr5/tzAnG2SjIIt",
        "WCW+ADhxWcKsA+HYiEXkV4s5zx906J2JtPW99x4HOeX0egTf30j2db5glRnLP5RzF8uFzKR+LwnqWZv/nXWKKOapsn++78mBZAAO0eMuYqTnKTHgzun8tjkS",
        "i1x7qAe1jUjfJ9+2WIfn4kky+3aN54F2r+3A2Jcy93gm9EZgRWyIMO6PTwxoLv+J9kBQ7Hf43w3QA+AN9DXIguvvSLIQVSM8g7B4XjviZFMZX2HnKBbyUh2r",
        "nd5l25yqTR0ZbBYq9s5HtUmzheSrvGbnRzXKIim5lA1GdxLv6QW8rVk4f9vbq+l3NFaOum+k7ffb6I+JYdq2xLznp5ieXhShjczXie2A7KtPt7/WW4fzWN8y",
        "S16hvS5/JaGMqrOjRRPD+9fLFpTRZ99SdUbhvi1o9aOVa+L2FrTiFDouFz62VXtcq1J2UsbsGsf+Kn99buHZmWhotKVB/ASm2HWY0FDwCMjbA3Vd4dXxPFVn",
        "DI0I9H1n2b/x/LstqXvWIvOzVmf63anXQj/KYlLuKnnHQw4uvhcZX3x+ZsVP9si+35f+1/p9PT53CnF443R4SQcFdVWS4pEAfvfqsamMGdjywr/3X5LJP5f1",
        "sGzgc2aiN2qn+vxybWwfjEU9E3+ENqIM3iq6eTbe9wnRPeMX0gbaDy+MZ+Dj6kZLkVkxsxXfGJLTdJOvkttA879Y+LwgUllFmLQ4MTKPbmyE8bQLRxMIT5QB",
        "0czPu4L7hI/lWP27j9WHy+i0+vceeCbFsVvQ/hcr1uEo59tPk5nxTuD3afrbTryq62OVrK7vj9Iw/dXLFzk+2L9Osq9V3xdWLutrJCSrs2XPi6EssW8JmyIV",
        "ORwR2o3EpAW9Uo1Ugh6l1Rr+W8Gn29FGD9aFOFvHb+br7Bhs+/iOoiJ+43d0EzrG8uW9iFzhfH0BGuvpQQuVmAJPlNqAnx22UyVPOcT61duaM+XJ3guNR5PR",
        "XD3W7z5CS2PhF+PHRr9D7ievW2c7iesAwvKbwv2zA8HZr/HreQlgowmfFV0f16F7wjY4OUtzgJz+TJI7By+MOtCYCr3zkVScxDYBV3v7AwsDOgrAczXinr/5",
        "I1rcsg2KaM13UvcExvnwh23EYoYiWVby4ONqyp9xWD7SQiZZjk6pLm08pZRn6/ayT1Nh+5w7EW3dC83Kv/iJbijpofCJ3EtbcGGsL8P7+SN9s6WzjLLqRMzx",
        "p05OTg5j+hFv90L6dJvytont7m09N7bioTI33yH4cdke2z8RcevM47aGZ5ankPA5YHJKImhWfK8/LXmhOlfm+8pZGxZ5+z819sBaPyBaozop/VSyGbXlRBYx",
        "P3eFJCiujwGdC1mI5tF73odlLBOYo7szi2YEz8bR69DECjiw3Idn0AWI8sl/LHFzS0j9B7T5pm7rXqfUE+g3x3O4ZxfTUnujn0D7b/PaPqCbpG6Gyi3x4PLd",
        "TlZfH8WHyNZr0V78LzqLapd8TXo9Gut9Pxh/1OYO4fqVmDc33S+1afF7PYTSbm3Fnp9IFiE+r4ud63BGmzay6wMw+FGOZ7JTx1rBtjamzP7uX5uh1ynSurG6",
        "DgZy4A7OmjTnT0/tRYSI89Dau2AW98Vh3jMNZ2XBewcr2ripVYM6NWyQsTfIej5siTMfEzti87kerJ8RHG6q7XWsL0V8/v3h2vBo67kvAy6kYbIMYXx4QBKy",
        "DZbjjPAD/yzvfTE87Y35Rnxblnk92xS5O8QdeCi+dops6WaHYpGy7l+pvzK7c7FTcW3bJr6laetMZyy3jdFeJ1espXloSEo0+B0/d2x1Ko6fPAIP/Vf0VXXK",
        "7sO6NhUndRk256gI7+CkZYubO+NaX64dls/Nz+mlvPiH0EMtPe9mg2Pp7EEoPij7+HKpAy+is4urTCBbRHr3k1PXBOnlNB3/y/wQ+km4H1v25zOnvyxL3pvJ",
        "j56918+mcBBaudS/ROYmRWmvQ+Mz02/PTh2FbCatSfBZDY0UmIL3iM7EDORXInjpJ4mx8p3k6fQngB4JK9yT6YXkDv77Kbwxmkzg+a1/OBBU+Q2/t/r3bCWO",
        "MErV+kxFU+BEXfd71tmekyKwHNB2DtCNdSM30ZWxu2Nflcfq+DZlgN1a0BdjT3ycWxiFzNqla1exux/KOTxO/j83jIWI0AplqYUnzrhx3uy0DhYzZ3wslM8g",
        "pa/qvr0Kpd/ISEZ7Vh0W/7se7SzrW1i3erUD080CeH+ULl20ZYWA/FLZbl6QOEBlXfPZea7l2UIvEBEjae9KjovAc/7KOTdSiDjTdfnoil4ztVSVwJWXMui2",
        "+KLI98KvaAm6CWXwtWdTZBa8mZ5ZrvNH08W0ZjlZtiPiLReZAj5hst3co+EzLWKeoSx//wsVnOFNC25Xt9HW5Mjzh+jLLWzL6kzjOwNr9zL+7RA0jIiTju7H",
        "x8gcd+eDWJWMXOB9KXYzaBAvXtUtvd+j/eUTAmd1ixM7ArpKIJupOinRzuol/Fx3wyI3LryeQs+T6/Bk9P9zTZV3ofkSkevzDDAGeHrsTHLuQraIBduC3Zwt",
        "S31Gnybz5izLifvmL/5koJxDFZ9V07j5To89E9x8tsJfQEXUDoye/6u5rSx5XMndma+Wkqe3yI8j8/s2jUht25H9y7V9C2/bP/l6ZfDVboEa1HkiB0f51K5k",
        "IjKZPP/di51efh2akdd9EtlW9uXaCjqreMM+bfLf7+V8pxL3TuN8gUUb9iHPJCsEvoBZCbZBs5OdKqKJPcpOoKXEjnNh+WBOx+2IJoxfvxqYjwnB0v1K2jsA",
        "2VtKK6PTrN+PtQGtjag4w/d4YnzWOhCLKhrVxn7e27K/u1eU/QJ/Dqj/PuSiqI5zcQmBq8JWkzYA+GcPPLhFzmBzkoONe3ZGmmuDa2A5HZ9uX3tKX2wtj3tf",
        "XyzbOin18bv6vPIZvZ1+pfNPBG3Onu9d0pgJZNEert1T6cEyxw8mJ1v9GEBZTlHLVkZPoPfg9b0WVC6uHeT3s1pw/Ss4Q9NWzNuuYFwfpJrv6qfLtzXn71eW",
        "+qDUA69qG1Z79Qimz8h6mRfFhEAbG+pnB6IvkvHk6Bb1wXjpWExW1WnDJwa+MbEJQ8gR1rf9xG6cs14fxgOJmNc36Zr83QYBqtIz3GN07LM21vgcFXahNZHl",
        "58SvV3rkk3B7C2zaFN3q9JFZ/ODZe0dY7c/Hf6lcnsNhVnDMzjNfnwzhvwzNmyrQg5X4LDyH9spv1dLAHaAfl7YB6xUyk8MqdokcKNfRAxyYFfI7dlbkEAd/",
        "DnTgMTprZe2KXXdwv9ejk0/aOFF0MZnxq73rKV7hjRzKV0bxYUPE9h5GBt4wTXZmZ+1+H1x7P5Jw9d0klG0E5shdmuxB1kP3yUzVFk+nMAJ0MLdxPoXrpKnz",
        "3vdPw9JIB5qRbN4CNpPSh/CnQYDbFqa8LLOuXnus4bH4M+azIvtwnzPww8uyLM74/FR4oY/DW1f04i2PMn4K6hup74eiMQ5GqTiUgWQ3wqxPG6aKv/emq7VJ",
        "0w9piaVTo6/1HHwNnh/stbAheZk0Woywy4H3FS152H9bjuQ/qZhx4VMTPkX+agnHtxJbctnSGv8o9BBZAa1W9sm2y18IeNUrmO03/4QWIsxS8zzehiCdfUDo",
        "QKwFO/5mhsgZAscbm6/Erysc+DQDNH9oegNeB9VwsyXsYJTj/ugCPtZ76IGJTd9+Ah4107v23yB+zIb2leXg+YYrJL49dqtoH80ZB9cobS+J25/eItvxu2fo",
        "Juhtap+s+SeH2VnkXWsdzkQHA5jT4Dq/FU0deA7PIlrXe78znaVsZwbvOTuB+kkCz5Nmfuau/5SRN4bqs/JedOpav411e1vKIi2Vd4zwv76W/7qJ/JptH/EG",
        "nZ5z1Nf+ZY1W+DtMxPMQsZf6ER+P6JrJR+Faftakn5blWSTDLryofZob21O5ycKHOVBXhBJcr3F2f7pPGzLPrwGc/E9Z92387nM3G4djy7NPAvC4MzFrROTJ",
        "WJlnRhHX6nQ92T8W0z1NkI+uU9n3uQJtq/wDpwT7JXanrsIn4gVt6Y1s08bc7thjC9Fx3O68GGpWlKGBTNCLe7Ny6RTGzdwcpTl+VME+WHnLbBYoHzuzZ3U8",
        "P98x/Mk7e5JlARL/Gw7AaCTbw/Ct45+BEX5GoJQgzvplvgKnoHqb47Z9sd6dAsj9hI7LhXQJY2pWKYnneSHuwtt7G6f0RnRwC15kaNz5PDaj3RPBjopy/3MJ",
        "i61aBe0ZrenmlGWrA7JwpSQxBKl8HOMxOx2OZfRbGdsRQIxavcWyVUhuZC54jvwcQV5TnenXP4mGkmu9eoyFKxTVtzRyKftnWMR834i+5L+fwDZ1+4G8lzLJ",
        "HaFHeVs78jOlpJVY3SgqnIG/YnUn/VPbV4xF9erdnbwDepJloM5c7Oa7yk6vltjQFDW6ckJrfwbdUpGgtCMPHgvlcI56xk7hY7nJa7oOthJLCTer5V7N7Emm",
        "YBb0EE7F97WkI5df8H7XUvY/qFGUkn11IajvBTzLkahsyXVRFyyXc1k3qTOIZeYrvx7reSr6oqhOLeO5WMoaapmGvW6nQM0cYIk1kro9L5mBCiuj9zmzotQ9",
        "a0F41bJ6Gp6pRgJnvUjL3oHfJstozYIq+CazYa5GxHqlc0fL1oukrCXp0PVY9DipZVE8RTauNlNWV5F3QOjLr/uUJZtZXXyRNEw9di8RH7mNEam+z/w1Jfvo",
        "POgt8Vu0huBKB993WBhXQ6F2+RlpSTMNraKaphWirQ7VV4aNnpzWweCaOVBMAyMCWFzLa4mFF7kF8dSnArVMfmH1oMg93MstHM6DVIb3Q2crL6FgYXiq/kos",
        "LNdqAXGxxdWR6rHI8fJzg3IUziaToUTTE9nzusFjUVMucVzXWoDyqt7upBmknJriBN4xmNaqaDLMTs+pSJFa+JkbbEFB/2ORD6oGuY/VawejMoOJNdl2U+JN",
        "PbfP7W0481GLQRi0j0L4LtpMOtuY204FtaSae/UNwsJaI6ngI4W18jolRtRz2McC0q6kbs1gI1H3NTiTVv8YPVAYXreg3e1KCeArXVJAP0Tprb43cncGLZoX",
        "viQVU/OjaRvyz7XsY9OQ3KYrhWy3ZjA9cTExfLZA3Rl9tydNwNXT5DjcyFjJJp/FhoQu4x3NXIxEr03GEQyGp0qagnhaz1FA921USzkWbW1oPOG9ykIrT9eS",
        "itqLTL4re1eYOcticyworcruVispZk1LdHXNp0R2jiJ35M5cQlJR59wdXzMuD0oOVMs6xEjzKLeEGKTkvszitZrGAbqR1OO46XIMa6b4HKYgL3qi+tZXwCDt",
        "dKXoLIp/kBsEZ5ytxkbWS7bsr8VOI70pOcWizYLb1dKwfAsopaUZNEvpoal6ktrUNUwPOu2aS5m0yF0ZuDszvW143KkZ1gAygeeithp42gdIrHwl8Flo2PKT",
        "xsVa4s1v0gomgfUnMCHvJUsWod7nDk7mcT7ZyH3+FyybSj3KwSwGxVraKaWF3lASET1MpQ0/sXqZWfwoZRJ90+b8ic1fa2LeMylXZXEux2aovw0JKKHK/7sl",
        "ZtY0t7HWSEAOrEts6ozRQhdH8wJwyBClLamB4aZZ08yEkscygaNao5Eai6Li9fCqTjmmpp7clRnJCfTcGWktt0fVPw6T3H/am/PEZtKH18HP38p75XHdGtST",
        "MBmzxrG7LuAmpFOXp+YFwNtmFqBeLj4goMnb85RADDOSppAemkqntWGVGGnM0aWQ7rmow6XpmS0F1g13BjS6ADov4N5h+T1VdEbhcEdqjTgFtFWv9JqiCQmQ",
        "DawWCsWZEqEpG12nC0iHjagdROJsYt50wLJJBA+gJsPwIOkSOJ+L0Tk8LJMcIyY3pA3N62VfSiipOoq4TM4wMXMhX0isc7GsLr4t+6h33dJOUzKppOVZQB8T",
        "WU7AGmQ0r5fGyxaWLlvGRtFzY1ODCd2Qh2SO7AJ1VYdjcL0gabGybXzw6GRhQyS+D5MIDaMrLK1YtsKG86whoJIF5yEHkM4DEMrC0kC3LYGkAcyWJbrMX290",
        "3VDCClFEMEYxC820JaRce0hq+hjKj2zbuhpKy8nBW2NtYlYZ3/aRxGSLOqcXTQtyRrrzaZrW7wMabj0y6gJIUsIGKtdh4o+xVgG1uumXrw2lAdsWMpHaNbNa",
        "Emj1NSNuoJheVEdBqzCnAAXPUyGzDuZdoEwRW9N5yPZZz2wu18hCdjEHRklYEmzmyNHN1YkEBdRGShpRuLSaf1nLa0Hq1J25LYt128wCuAzHlUcza4gas8KC",
        "soQ9hy3vTxKWd/sAiNS4/F+42J0AfEolh0sBBRYSgGf1b+Z9dC+MfaAWXL+F+zSX8nNWzzqBrCgluqSSBocsqCm0XRY2HcqsFZH6tFCNFObFZLyhIw/YtIG1",
        "p9Rb0w6LtjS89dnQVvl6JvXbuGXNgldN7ZnkdUNNYQ/5Oq5Xy7TyXT9PqhwILJ81zZXrFg5xelDify3ROxxZVMvLmq6lWFlHoja+XnlEXyy/GhjkpvUQj0sC",
        "uMJ6njQ9yb5qlw3OWi2uPVo7DXVfL7Vmswbmu3/MOsLL9Mu5HO1hQWisNXu0iT+KAeo7wHcb2m6FEmjFa6QRLuw97ReS5TN75YQ0OSbd1hPUjo0ows2KYK/Y",
        "WBu5ZQVNApbzNDjH5Zt+kHolroXaxjpb7y0ciDcCthzOR/IOQW+B5gUk9tzsIDhSRa52KOoh3UtaaT0qm3pjEdqCsCFzWDRzvQ+l9VW7hQ7OaXqbdZXEbYrS",
        "VgQlI2N3Tu3a65X7P3VPTm26OFjed3FeVPN5vWOHqmW+lKRkPS0hpUVIcku7c4MB9cTCdrDya0HppQCz2gjtrSWdAb7WiMlzaWcW3gGo2+PifMBITK58XMts",
        "qyXf78jCsqGniyXAUijGDWT3jpjd2Oll09ELOgRcgS0YSiX1yG5jkfUzVgE9M43ILrmxs9SFJcLVs/IiJmWkQHoKzk13WNYt8aVIojpNUi/1f/A+C+819g2M",
        "PLKvlgc0ICVFeWu74dDcGrCUFi0ov4VZnqxt1SxsHMKak1Vmi3N0gI4E6X3KmuMl07Tkl3re3+b7ibJuDfT2gYoM4mvN1dAADnZUWiXkjJdaYD3xuDGyKSqg",
        "PNLjWuwqNeAOVsBuGdXrEhS0Ate8EkUlR+X4ltY8OaWvJWHU+Y5FZ47ScD29fc0NYETT0IK8Ge1LrUr6yoIWgFTNs9S4M2gxK6Cen8D+1Vz9PLV+Zwy3+qYO",
        "J+L1C+m/l5yrjtyjvKm7xorM1idL+mHZ6xuR8Rt6XQD7Tx31UiPUlKIzD1EpCbtMz4ntGRLitnmR2vCCMGkKiKYBrwffbqXlr7q176KxK2mGqaxjAQrvWDF6",
        "wPc2EkeyyWJ7BsbWWK5ng+tyzRtrxkAE9zOaKAQxpkXWhDZp+pvInYtKX+s+tlYCbNkWL80szscpWV8k95I9KlzkFo81niqJC8GGkl1SsD6z9i2cKKtDWpNa",
        "/DyL7RP1ZvJA1mn5OjbzWohH2ZatPEypmP2ryO11EbMINKE/Tt4EOiCzyOjvMr33nndauySB+TNr1NE4imqPy4ilXO/vJ95utWtxAzprLdf+LFHtqoC0KERB",
        "MwjvZsiSoyOTSklUWYPMvlcWwZhEzU4zD2itoDzjrEXAIiXWQH+/dlvDTC35O4QFju8e+767AsMZFW3oHV1ojRuYGet3LTSv6l0u5qIzrYAPtBGHbf1KTksN",
        "FD3opVW1G3qm+FOn0BYSYJWU/hX9UwDbBKGYlY2tkd7CAsVmi+tDIb23kDSl0Dvpnbm721AroQTXZlPxurAPctCLoMPeC+LyZc2yqAxQNkSzm+dipDVHQBfK",
        "G1m/kAUq3MMMyvIhLbUA/sh9fdqWQS+FXq6epf0vest2emXhVd3pS+qZkC8beb0FTeqtalI7Z9zqZGrscjXqLLCDZPuZit3ujPlxMVypeX6rhcUp6tCCm7k6",
        "VE1a6YqIhKTKD3C0a2BxMJ6SHFeKINWoK1uzsW+klTydS0yNLLTf0AkwopHb1p0BWQPghOhLUHLR/K1w/Ff6VtKWjsy2HhSpnt/Mt3TX3BWahPygiixGyR1r",
        "v2fNceOeGpzidSrulHWZL5nfj2X5qOUxvaU7ta2ezD4wAFWuz8qry8K4Xhrv1CroyiNySdayjahdtplF1qbvC5679L0Zkzlcaye3ztSAL2JT7hA0PepWAC3Y",
        "xUcmMUlPg3YgCuXDVO0zxXhLYfRnyzpQQyF8tTXECs/xHOyb5JFep8AqD7WPrNLqEdDO+xu7tl1L5kohfBXmjlUnrxsakiPPL6hTSgT9lcd8EtJNGmkHhJ3H",
        "1Qtrd9PFFOYD2pk5dte0gL6O4Pua6/GThVe7lKu5/6/4pq+wEKqVnViW7sTTBOQKrOfuTpShhZ0iGif1JPMwzU6E5VHouzVH/uoNbDudli7f24FXRxLCNgMt",
        "j+cBL139jV3al3ODNh7J64L+jE2o52dyLnNrjds7clZ0SHeurLmFLW+CtqTfUmhViP2JlEk8Yie3v2tfVXOURm1RygsysyOYPDi5FCGNrNaYb1Hiwrkrq9Am",
        "jL8c0l6wLEIna0X/REtFjpydWumtUMo1/XO4g1PBOVx/X+Bj06nsjpKO1C2JsJEHvLFyQ5tqwR2HutnvqLAfIjv6z/V6zqDlvtMeVSb8duqWpBP2x2/kzRBE",
        "YlEn/voBlnAZvSejMXWcRxaUNdKwFVZYB5uZb/HQ2lUetWVC2p71LuHMtKam7dXD9uQsOz0rJWqtKdoJKU4W2AUKQ8J4iUb5eCFXf82xNPqr1uw3dll7LkWE",
        "b9ZjXNrx3lA8oQhJXTmU+bg+aWg74y1A0qhbNvBCSxwNCKvEsv/Lr7v1nsxABgchFQYoUWHR8MLdA3H2HJvGspP2QvZuVzlayTFqzg5n08PHTidri44+iUVd",
        "ZA7Xt1royIN2cBtrLehAq3Xheydnteo+oLC/XoyKoIDHVj2PWn3cFtx14Gqtlf4oao01UAV3CPpn9wfli9ipz/6OCfRp1GuqM9feS4lL0+uQGqQOL+S/2TlG",
        "NWs9sJmFuoftTV9PoZdOXe7cVGr83h5LxEPAeD/Kld1h+sr2ZHN3dx+stRT0PhErs0ID8vmIExnA9dC8b1k3jwy1pPQBqWijQI73eB6zdEPMraOAH4AbEQrg",
        "2cmojTeCusaqGo9/bvj0UeiBuSOtxded9NAsYpE5icbk1LNHVu4e9YaeikkzQ36kctr0PUt8nz3XQzMTGoODpxqLvLjXjMelhyxk4P9mpna4BxjpMEyzrPrD",
        "0l7T8Ojc2idKQI/zII5m3Pc+BTGmiYkGq3v2a1tKq+s6ao5HW6FtcCGNbGDuSHnGY7CkKR3Qa9qO4EiDuxOJRfMdKHa6o06Q9sdkeNs0qyWrsJoDutiU9KAj",
        "g1CoBaiYtUvC/wobajPT+nHOoxShB4/x0wnie3ce8r0GtuzUs65BudqK0Omnd2frcv02PAt/yMaj9mcHVFomrTnMUesTVDgfbFirpRDRSsy7ilPpWtofWoYU",
        "HcnrScAemEhbny+35cjai0NKDpIZJWoQ2+VKjXq0Rqle0dpGJXffar6eKGJj9U5xp7MPJfCI6f8MFmyOCplxDwEPlqZNry3LRtPiZiitaS4oLNBNtRMl/eWa",
        "qI0cCdYuHQrtDyrrXRKObuIUmseVNqDuCDReH979OZbUUnd26pm2uVk6lIozrFXEXXN8TVvxnG6bDsV08Qzyi04LjvW8Wblj3zRQSd1VH5LobPjXvd3pOnKt",
        "ACiNwgBacfJm5nPlWhaw6RldLXN5fxfoR+9SovR9RWUmnyygryAYpdJgvruA0heQK7W2gSMd1y8onKQiRWZRC26Ja0RrCr4JSBM1ayfY382xd7os6Uuv18KJ",
        "C/H20rMgRiQokhW8U/pIFu66lDSpkUMplq2tLgQidDJh9WyYVZT1Bhyw7nLgmAdmgvJKG5nUrk0Op5pj2QFWRrAy5JilJloLxbUoC6ozWzUvkrtTr5ia8EiL",
        "rFe4U1NTa8zyYGtG9kcUlJlPYFcca20YpjXoWxyw2Aq60qFzZ1iyP/QHTuXecw6psc7aUdXnyMrqZHiYxCTYPrrHjdRZQXlXuRa7ReRuGtb6rTWUerQM2EeB",
        "H15sXzMfAHlDWj22TqgDmPUPrDKFi2G5q5PW/R2BUv5qZHG7MPQaUNbBhmo9lc8q91TCmnLUWyj3LOX820YqKFA9qwfnvZ547eZVtgzX2qutq451q4bqaSs7",
        "jtdm0IML5qqQe7ZZ4drSdL31Uh6qVWJPTUfg1Z34LK15aq8sNzKgaXGQDiOX8TZDEkEz72xD4gzPNYztrIfKpZU2IfeLlHmAFCia88Tba+7MCl9LcXf0SmyT",
        "dvA8MELLBmivVJWpoW7F2TRi+zWJ55nvZA1oVu3YSJuItIvklZAv578G5EMre03q7P1wSqbm3bbEGI2saWJXtY25lgdlTqnR69WWa/mf+wJ1ejy2N9QXMwtv",
        "QQahTo87N9uyW7jWJl+y07iZDNTvpI+8F0Ha2927yxppHchVIb2rgNzNjjGR/jXalg5mtSPz7KuldFuzdiJdu5cdT9eRVa4PbaNl3l798zgHsnMfKftlLTQr",
        "kTpqvtdNau/LeflMrB1aBaVG0I5UE/u1SYdrO005DDInFhjMaS8zO7lrmdKZweDT1N5pUzFkHXlMKoPz0+lTYduqlQUsmWkjcyx8Bl6pSz9rtj905mOhsDR1",
        "AHyoZTUfMgmIALZke/ZFMwnGf6J+KGh3TMNaEfB7yAxGA+t1pvVux88cWLayakmihnwJvxOONnF3ysw4mfdDXdsCilIK6QhFb+uIvnpY+hC2DLhOVNxnGrQj",
        "mlpTX9toSFzryFAorxGU7DjNaNr7Tf5OT+ZFrcj+11uv57zRYuGrPedmi3LNoGRRU3aVRPhwFGa/BzH5iOFPhw2ztIWMkrm8tWF0KmcF906reWxd0W2FxdLL",
        "v+7HIVXoLWxfqy3+Fa2lK2Q98uhcJ6TCmbEi8zkMeLXVMzf3jqJCBYiUZTtIbPcIBeJ+lPTT6UVqd1XvolkexTHLVh3amu3coVmljFrtwad91YoE7AnZsqtH",
        "dWqx3X4lDeWQ21hzVL6r58iKwgtoaY7lIST99RIWMkc26QZ7vvU0bBvvdHQhkd8D2oVF5GSRVM4Z4D6FDcskOhtJw7dC5HDfpYqrBnAia1brJjI+QbTamVTr",
        "iQM8v4ymj58cpn3DUSZ5hTxg+4okwgKuINyR1XPIcYHXUB7d78/9uYBY2bT34jK/R2y+OG9PPZ6SBOw/eSBvq9qZT0zdRR6MqMiAPxLnQIo7DkCOZ6+JEgNy",
        "fn8rv4jBca675EWVz6zjswilrQbIiFEzMh34a+Vk53vm0gaNpD92Cu1X9aDlc4Avp3hcuWnpjXWv331T1+KmVnctsX0CxEoqLL1V5lFQMdSJ+rbu2HFqMTuz",
        "Zbdq8BkuwvA1O2oyar9Ajt9o5uUJi/DvPnnT8cEv3HxouUMlLVoiroHIeFjUMs+ex+1LA9KADqLkU2/Xpjsxe0RBK1EwxlDm4xIRG4YSQR6aM/2jAayplk7u",
        "RoGpekMZrpBrCQxQxmiEfn9GSUpK3SHWPLRB5y4VqWUhXhqgEknDjjmyvID7hkYatBShXO1odQBqLc4nUNaDprIZluu1mUStM2zfAVAYLV9n0nM/j0mt3YLe",
        "tTzN3IWCWA/N3M5fVhh/vaBM1yur6zslu/bzWxWWCmFJsfh+AWyqAJ8zZd8twlJ5FTfLWsr/MI+F0AZDuZ3yCsgF1pDhbjXV7ySKcz7N1blsQetVcqHllwYk",
        "SbPfrTW2ekmrDMyk3gXiBCy6KvWtOpQNE+T76iWODOrsxxWaf3ZaPMuKWa6yrFp6UR1kqRH3/aMf9rf14Uh+BJR5+Vpyphk03R0v5aEFrBa11LEYmBZT3dfU",
        "5T7NROTx1znMNS3upWLWsoodiCSSe1RaNvvkRuNXFpWmnXkhr6QIiZBvi5YaIqCmSd23OygfLkC7ess8gP3VSqv2JfXklHqGXO/tEpZ1oXXkUJ7UdNrTDRqu",
        "P0RqWTLs3B0JoBC5sZHWsmBW/vBunG9zzWzJKAzh/ioSF1jjGkZqSNqgJnoHnPckqed9ACQLbXGw7Ztd3JoxIGvk7ukktjWyF5/vzpDHROrwstTZW0hC8pXM",
        "URnaPwjHleTNNGAHBjELtcCOSWHHnAb4p45V8riO4fkd7q5c0nLWYfalXEfy5eDcIO0for1n5FrWOU58/pUbPWxAHo+H5VH7QLc21KqWWv6nnhRR87C66dj+",
        "ZD7s8r6PI4E2Qn4fRqfXJ8yIfnfy3cfCaAIoigW6Px1mZrJKvhzK6moibzUX6if1cG03N2cA+bqk0A9TaH2uRa1yUIPppXJ8C5nQxG6ydZc4dvEkktkgpP/m",
        "nh0q0/V4UapOLhkhdWUonPsgrbnaU1bLHUk69dd+kdZbWGEHaJpSZN0GHzKwFtOwnUJJBs1gTrKYfKboREfrfX7k8/ZG3kKWzoJSC4x8AHSxd+rYSCyJyuBS",
        "B4raesHa1TvPYH+hE/AxBw5JlS24k9fWleoyiQ9Bm9s3U+SegOJBVO8rsZgqPdaqKP6+jrbG89UGJWE/5rbLyjHgzs+AgI9MkbXgyUCeNJDtLTG+HqNXkMZI",
        "iKvRd0gJ2/omL3LlU9oZwHyW4WqA8aMCGQ7qHgeqcf/fQowtirsD4CkCjsW4nuvzgJycYWwmhJ+b42EKo5pdnM1DsERwZzBrsU8iOVIzjVl1WmpocrUUOaCB",
        "tkXEhZTjTa90phoCO5fOOm0CDt60uaizh9CNQrDqtPuVGwpn9v3C8Ti2ZS6QsxDAo39ad6RX42EmI7B15Jsd7RHa9ZCe/IlnC3Z3N+3ZD1lofNmMS0rM06Nb",
        "75jXoRyQhXAqsHbz0BoAFkgEs14VOvN/My/aOK0ZSNFZYXvo2XpXGoGgY8m2qEYGuUp0Zw5wlFpIx+BQ7RDyZA5jlayZgF7lrvecp58WeVvaiB5nI4M6r4XB",
        "VT5t4nxTsLPbVJpMGrfwFNpToB7KGxo8jaZXqqhLM49xyVqmqPjAJGIhdvRUIZ041DXqu19hrUvtOAw/hyRsozN3VlqCfP9zI5lnHg3P++axE+36cB+rpm5B",
        "4lBSzzrcuUs9OIZiDDLNR5OYTdPAM+yX2icu1SVuZoV6XgtnYc9b6p6OhgnPmqhJHhrZd6jkhl5sVXVmfd8+koctgDWbu3Fp3oEz916sZSjuLRvM4m9leE9C",
        "EX3xnZqSNmVNbxYb0VgRN1NMA2qJaSiGuBFeFRIO0EdQcp+U7fA14eoV0a3eKS5QE+htwaemdGqYe4rJZmnv8NwBnOuyTiKRmQqSWrU/paWbNO21khRJUGMI",
        "fR9YM31TL6tUZmd7qCeG+msLDtuXyNRZYR2aysKMI3WXAoGVVaT+2i60/FOoPbE0uNOqZtrZ26/5+1S5J4sxi0TWkRvbiqZtnq99h5szIrO5p6ILtUTbbG1t",
        "KbBXBbVrebYzg7+Da/V2eW0qObPInmqdz1XI86u0pBOySFpnbQQxL4FWrUYYs5Rnqnzf9PIuFbHanSjlApxfHehVVDqrp/Js8YCkWWtnXywLSqwJgqd5WLI/",
        "84C398gLRR8Su+Wa9uUpAicAIRSLEzZXd6bPesls34R62gx6L3VkrU9/ZNmgHM0hdKao9DHtBNJVf24JjOkbjcicFbmrt6heNcCcsVlXY2oq31neo/8D",
    )

    /** Word index of each slot. */
    val hashWords: IntArray
    /** Word length of each slot, 0 for none. */
    val hashLengths: IntArray

    init {
        val raw = Inflate.inflate(Base64.decode(PACKED.joinToString("")), ArchiveLimits.UNBOUNDED)
        check(raw.size == 3 * SLOTS) { "brotli encoder dictionary hash is damaged" }
        hashWords = IntArray(SLOTS) { (raw[2 * it].toInt() and 0xFF) or ((raw[2 * it + 1].toInt() and 0xFF) shl 8) }
        hashLengths = IntArray(SLOTS) { raw[2 * SLOTS + it].toInt() and 0xFF }
    }

    /** Hash of the 4 bytes at [at]: `(load32le * 0x1E35A7BD) >>> (32 - bits)`. */
    fun hash(data: ByteArray, at: Int, bits: Int): Int {
        val v = (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8) or
            ((data[at + 2].toInt() and 0xFF) shl 16) or ((data[at + 3].toInt() and 0xFF) shl 24)
        return (v * 0x1E35A7BD) ushr (32 - bits)
    }

    /** First entry of each 15-bit bucket in [lutWords], or -1 for an empty bucket. */
    val lutBuckets: IntArray
    /**
     * Entries as `length or (transform shl 8) or (index shl 16)`, with bit 7 of the length set
     * on the last entry of a bucket. Transform 0 is the word, 10 uppercase-first, 11 uppercase-all.
     */
    val lutWords: IntArray

    init {
        val dictionary = BrotliDictionary.data
        val seen = HashSet<String>()
        val perBucket = arrayOfNulls<MutableList<Long>>(SLOTS)
        var count = 0
        for (transform in intArrayOf(0, 10, 11)) {
            for (length in 4..24) {
                val words = 1 shl BrotliDictionary.SIZE_BITS[length]
                for (index in 0 until words) {
                    val start = BrotliDictionary.OFFSETS[length] + index * length
                    val word = dictionary.copyOfRange(start, start + length)
                    when (transform) {
                        10 -> {
                            if (word[0] !in 'a'.code.toByte()..'z'.code.toByte()) continue
                            word[0] = (word[0].toInt() xor 32).toByte()
                        }
                        11 -> {
                            if (word.any { it < 0 }) continue
                            var changed = false
                            for (k in word.indices) if (word[k] in 'a'.code.toByte()..'z'.code.toByte()) {
                                word[k] = (word[k].toInt() xor 32).toByte(); changed = true
                            }
                            if (!changed) continue
                        }
                    }
                    // Latin-1 keeps one char per byte, so equal strings are equal bytes.
                    if (!seen.add(word.decodeLatin1())) continue
                    val bucket = hash(word, 0, 15)
                    val key = ((if (transform == 0) 0L else 1L) shl 40) or (length.toLong() shl 32) or
                        (index.toLong() shl 8) or transform.toLong()
                    (perBucket[bucket] ?: mutableListOf<Long>().also { perBucket[bucket] = it }).add(key)
                    count++
                }
            }
        }
        lutBuckets = IntArray(SLOTS) { -1 }
        lutWords = IntArray(count)
        var next = 0
        for (bucket in 0 until SLOTS) {
            val entries = perBucket[bucket] ?: continue
            entries.sort()
            lutBuckets[bucket] = next
            for ((k, key) in entries.withIndex()) {
                val length = ((key ushr 32) and 0xFF).toInt()
                val index = ((key ushr 8) and 0xFFFF).toInt()
                val transform = (key and 0xFF).toInt()
                val end = if (k == entries.size - 1) 0x80 else 0
                lutWords[next++] = (length or end) or (transform shl 8) or (index shl 16)
            }
        }
    }

    private fun ByteArray.decodeLatin1(): String = CharArray(size) { (this[it].toInt() and 0xFF).toChar() }.concatToString()
}
