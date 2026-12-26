package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.telegram.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaPlanTest {
    private val defaults = MediaOptions()
    private fun audio(vararg list: String) = list.mapIndexed { i,lang -> Track(i+1,"audio","aac",lang) }
    private fun order(vararg list: String) = Languages.order(audio(*list),defaults).map { it.language }
    private fun video(vararg tracks: Track) = MediaInfo("mov,mp4",60.0,1920,1080,"yuv420p",false,
        listOf(Track(0,"video","h264"))+tracks)
    private fun expect(reason: Problem, block: ()->Unit) {
        try { block(); fail("Expected "+reason) } catch (e: MediaFailure) { assertEquals(reason,e.problem) }
    }

    @Test fun hindiOnly() = assertEquals(listOf("hin"),order("hi-IN"))
    @Test fun englishOnly() = assertEquals(listOf("eng"),order("en-GB"))
    @Test fun japaneseHindi() = assertEquals(listOf("hin","jpn"),order("ja","Hindi"))
    @Test fun threeLanguages() = assertEquals(listOf("hin","eng","jpn"),order("en","ja","hi"))
    @Test fun regionalLanguages() = assertEquals(listOf("hin","eng","tam","tel"),order("tam","tel","hi","eng"))
    @Test fun stableTail() = assertEquals(listOf("hin","eng","jpn","tam","tel","mal"),
        order("Japanese","Tamil","English","हिंदी","Telugu","Malayalam"))

    @Test fun commentaryAndSurround() {
        val items = audio("hin","hin","hin","eng")
        val result = Languages.order(listOf(items[0].copy(title = "Director commentary",channels = 8),
            items[1].copy(channels = 2),items[2].copy(channels = 6),items[3]),defaults)
        assertEquals(listOf(3,1,2,4),result.map { it.index })
        assertEquals("hin",Languages.infer("und","हिन्दी Stereo"))
        assertEquals("jpn",Languages.infer("ja-JP","English"))
    }

    @Test fun defaultAndUnknown() {
        val items = audio("und","ta","ja")
        assertEquals(2,Languages.order(items.map { it.copy(default = it.index == 2) },defaults).first().index)
        expect(Problem.CHOOSE) { Languages.order(items,defaults.copy(pauseUnknown = true)) }
        assertEquals(3,Languages.order(items,defaults.copy(manual = true,track = 2)).first().index)
    }

    @Test fun strictHindiNeedsTag() {
        expect(Problem.HINDI) { Languages.order(audio("en"),defaults.copy(strict = true)) }
        expect(Problem.HINDI) { Languages.order(listOf(audio("und").first().copy(title = "Hindi")),defaults.copy(strict = true)) }
        expect(Problem.HINDI) { Languages.order(emptyList(),defaults.copy(strict = true)) }
    }

    @Test fun incorrectDefaultRequiresRemux() {
        val info = video(*audio("hi","en").map { it.copy(default = it.index == 2) }.toTypedArray())
        val plan = MediaPlan.build(info,defaults,true,true)
        assertFalse(plan.direct)
        assertFalse(plan.encode)
        expect(Problem.INVALID) { plan.validate(info,true) }
    }

    @Test fun silentPassThrough() {
        val plan = MediaPlan.build(video(),defaults,true,true)
        assertTrue(plan.direct)
        plan.validate(video(),true)
    }

    @Test fun preserveHevc4kAndHdr() {
        val info = video().copy(width = 3840,height = 2160,hdr = true,pixel = "yuv420p10le",
            tracks = listOf(Track(0,"video","hevc")))
        expect(Problem.HDR) { MediaPlan.build(info,defaults.copy(hardware = true),true,true) }
        assertTrue(MediaPlan.build(info,defaults.copy(original = true),true,true).direct)
    }

    @Test fun webmConversionRequiresConsent() {
        val info = video().copy(format="webm",tracks=listOf(Track(0,"video","vp9"),Track(1,"audio","opus")))
        expect(Problem.VIDEO) { MediaPlan.build(info,defaults,false,true) }
        val plan = MediaPlan.build(info,defaults.copy(hardware = true),false,true)
        assertTrue(plan.encode)
        assertEquals(setOf(1),plan.convert)
    }

    @Test fun noSilentSubtitleLoss() {
        expect(Problem.SUBTITLES) { MediaPlan.build(video(Track(1,"subtitle","ass")),defaults,false,true) }
        expect(Problem.SUBTITLES) { MediaPlan.build(video(Track(1,"subtitle","hdmv_pgs_subtitle")),
            defaults.copy(textSubs = true),false,true) }
    }

    @Test fun synchronizationCheck() {
        val tracks = listOf(Track(0,"video","h264",start=0.0),Track(1,"audio","aac",default=true,start=0.02))
        val plan = MediaPlan.build(video().copy(tracks=tracks),defaults,true,true)
        expect(Problem.INVALID) {
            plan.validate(video().copy(tracks=listOf(tracks[0],tracks[1].copy(start=0.6))),true)
        }
    }

    @Test fun oldJobAndNewSnapshot() {
        val old = """{"account":7,"episodes":[],"selected":null,"title":"A","localUri":null,"video":false}"""
        val job = Json.decodeFromString(Transfer.serializer(),old)
        assertFalse(job.video)
        assertFalse(job.media.processDocument)
        val pending = job.copy(media=defaults.copy(primary="ta",strict=true),awaitingReceipt=true)
        assertEquals(pending,Json.decodeFromString(Transfer.serializer(),Json.encodeToString(Transfer.serializer(),pending)))
    }

    @Test fun initSegmentsAndUnsupportedEncryption() {
        val url = "https://example.org/main/720.m3u8"
        val content = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:1,\na.m4s\n#EXT-X-ENDLIST"
        assertEquals(listOf("https://example.org/main/init.mp4","https://example.org/main/a.m4s"),
            AdaptiveMedia.segments(url,content))
        assertThrows(java.io.IOException::class.java) {
            AdaptiveMedia.segments(url,"#EXT-X-KEY:METHOD=SAMPLE-AES\n"+content)
        }
    }

    @Test fun hlsAudioGroupsAndFlags() {
        val master = com.lagradost.cloudstream3.utils.HlsPlaylistParser.parse("https://example.org/list.m3u8",
            """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Hindi",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="hi",URI="hi/audio.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=NO,AUTOSELECT=YES,LANGUAGE="en",URI="en/audio.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=640x360,CODECS="avc1.42e01e,mp4a.40.2",AUDIO="audio"
360/playlist.m3u8
""")!!
        val selected = AdaptiveSelection.from(master,master.variants.single(),"verifier")!!
        assertEquals(2,selected.tracks.size)
        val hindi = selected.tracks.first { it.language == "hi" }
        assertEquals(5,hindi.flags)
        assertEquals("https://example.org/hi/audio.m3u8",hindi.url)
    }

    @Test fun explicitSingleAndOtherPriority() {
        val tracks = audio("ta","te","ja","hi","en")
        val p = defaults.copy(others="ja, te")
        assertEquals(listOf("hin","eng","jpn","tel","tam"),Languages.order(tracks,p).map { it.language })
        assertEquals("hin",Languages.order(tracks,p.copy(keepAll=false)).single().language)
    }

    @Test fun fileAndProcessingDefaults() {
        assertTrue(defaults.processVideo)
        assertFalse(defaults.processDocument)
        assertFalse(defaults.local)
        assertFalse(defaults.hardware)
        assertFalse(defaults.software)
        expect(Problem.DISABLED) { MediaPlan.build(video(),defaults.copy(processVideo=false),false,true) }
    }

    @Test fun invalidBoxBoundaries() {
        val file = File.createTempFile("bad",".mp4")
        try {
            file.writeBytes(byteArrayOf(0,0,0,80)+"ftyp".toByteArray())
            assertFalse(progressive(file))
        } finally { file.delete() }
    }

    private fun run(program: String, args: List<String>): String {
        val p = ProcessBuilder(listOf("/usr/bin/"+program)+args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out,0,p.waitFor())
        return out
    }
    private fun probe(file: File) = MediaInfo.parse(run("ffprobe",listOf("-v","error","-show_streams",
            "-show_format","-of","json")+localInput(file)))

    @Test fun realSilentContainersAndFragmentedMp4() {
        assumeTrue(File("/usr/bin/ffmpeg").canExecute() && File("/usr/bin/ffprobe").canExecute())
        val dir = Files.createTempDirectory("silent").toFile()
        try {
            for (format in listOf("mov","flv","mpegts","matroska","mp4")) {
                val file = File(dir,format+".bin")
                val flags = if (format == "mp4") listOf("-movflags","frag_keyframe+empty_moov") else emptyList()
                run("ffmpeg",listOf("-v","error","-f","lavfi","-i","testsrc2=size=192x108:duration=1",
                    "-c:v","libx264","-threads","1","-bf","0","-f",format)+flags+file.path)
                val input = probe(file)
                val plan = MediaPlan.build(input,defaults,progressive(file),true)
                assertFalse(plan.encode)
                assertFalse(plan.direct)
                val output = File(dir,format+".mp4")
                run("ffmpeg",plan.command(file,output))
                plan.validate(probe(output),progressive(output))
                run("ffmpeg",listOf("-v","error","-xerror","-threads","2")+localInput(output)+
                    listOf("-map","0:0","-frames:v","1","-abort_on","empty_output","-f","null","-"))
            }
        } finally { dir.deleteRecursively() }
    }

    /** Exercise actual command construction and validation against a local, synthetic, silent test pattern. */
    @Test fun syntheticRoundTrip() {
        assumeTrue(File("/usr/bin/ffmpeg").canExecute() && File("/usr/bin/ffprobe").canExecute())
        val dir = Files.createTempDirectory("synthetic").toFile()
        try {
            val src = File(dir,"incorrect.mp4")
            val dst = File(dir,"prepared.mp4")
            val sub = File(dir,"sub.srt").apply { writeText("1\n00:00:00,000 --> 00:00:00,500\nTest\n") }
            run("ffmpeg",listOf("-v","error","-f","lavfi","-i","testsrc2=size=320x180:duration=1",
                "-f","lavfi","-i","anullsrc=r=48000:cl=stereo","-i",sub.path,"-t","1",
                "-map","0:v","-map","1:a","-map","1:a","-map","1:a","-map","2:s","-c:v","libx264",
                "-threads","1","-c:a","aac","-c:a:2","flac","-metadata:s:a:0","language=jpn",
                "-metadata:s:a:1","language=eng","-metadata:s:a:2","language=hin","-metadata:s:s:0","language=eng",
                "-disposition:a:0","default","-disposition:s:0","default","-f","matroska",src.path))
            val info = probe(src)
            assertFalse(info.mp4)
            val plan = MediaPlan.build(info,defaults.copy(textSubs=true),false,true)
            assertFalse(plan.encode)
            assertEquals(setOf(3),plan.convert)
            run("ffmpeg",plan.command(src,dst))
            val check = probe(dst)
            assertEquals(listOf("hin","eng","jpn"),check.audio.map { it.language })
            assertEquals("mov_text",check.subs.single().codec)
            plan.validate(check,progressive(dst))
            assertTrue(MediaPlan.build(check,defaults,progressive(dst),true).direct)
            val mkv = File(dir,"copy.mkv")
            val document = MediaPlan.build(info,defaults,false,false)
            run("ffmpeg",document.command(src,mkv))
            document.validate(probe(mkv),false)
            assertEquals("flac",probe(mkv).audio.first().codec)
        } finally { dir.deleteRecursively() }
    }
}
