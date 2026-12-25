package com.personal.tclsuboverlay

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class LocalWebServer(
    private val context: Context,
    private val port: Int = 8080
) {
    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val fullPath = parts[1]
                val path = fullPath.substringBefore("?")
                val query = if (fullPath.contains("?")) fullPath.substringAfter("?") else ""
                val params = parseQuery(query)

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(":")
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val contentType = headers["content-type"] ?: ""

                when {
                    method == "GET" && path == "/" -> {
                        sendResponse(out, "200 OK", "text/html; charset=utf-8", buildHtml().toByteArray(Charsets.UTF_8))
                    }
                    method == "GET" && path == "/api/state" -> {
                        sendJson(out, buildStateJson())
                    }
                    method == "GET" && path == "/api/files" -> {
                        sendJson(out, buildFilesJson())
                    }
                    method == "GET" && path == "/api/fonts" -> {
                        sendJson(out, buildFontsJson())
                    }
                    method == "GET" && path == "/api/search" -> {
                        val q = params["q"] ?: ""
                        sendJson(out, buildSearchJson(q))
                    }
                    method == "POST" && path == "/api/upload" -> {
                        val body = readExactBytes(input, contentLength)
                        val boundary = extractBoundary(contentType)
                        if (boundary == null) {
                            sendJson(out, JSONObject().put("ok", false).put("error", "업로드 형식이 올바르지 않습니다"))
                        } else {
                            val uploaded = extractMultipartFile(body, boundary)
                            if (uploaded == null) {
                                sendJson(out, JSONObject().put("ok", false).put("error", "자막 파일을 찾지 못했습니다"))
                            } else {
                                val (name, data) = uploaded
                                val saved = SubtitleStore.saveFile(context, name, data)
                                OverlayController.notifyChanged()
                                sendJson(out, JSONObject().put("ok", true).put("name", saved.name))
                            }
                        }
                    }
                    method == "POST" && path == "/api/upload_font" -> {
                        val body = readExactBytes(input, contentLength)
                        val boundary = extractBoundary(contentType)
                        if (boundary == null) {
                            sendJson(out, JSONObject().put("ok", false).put("error", "업로드 형식이 올바르지 않습니다"))
                        } else {
                            val uploaded = extractMultipartFile(body, boundary)
                            if (uploaded == null) {
                                sendJson(out, JSONObject().put("ok", false).put("error", "폰트 파일을 찾지 못했습니다"))
                            } else {
                                val (name, data) = uploaded
                                val lower = name.lowercase()
                                if (!lower.endsWith(".ttf") && !lower.endsWith(".otf")) {
                                    sendJson(out, JSONObject().put("ok", false).put("error", ".ttf 또는 .otf 파일만 올릴 수 있습니다"))
                                } else {
                                    val saved = SubtitleStore.saveFont(context, name, data)
                                    val cur = OverlayController.instance?.style ?: SubtitleStore.loadStyle(context)
                                    val updated = cur.copy(fontName = saved.name)
                                    OverlayController.instance?.updateStyle(updated) ?: SubtitleStore.saveStyle(context, updated)
                                    sendJson(out, JSONObject().put("ok", true).put("name", saved.name))
                                }
                            }
                        }
                    }
                    method == "POST" && path == "/api/delete_font" -> {
                        val name = readBodyJson(input, contentLength).optString("name")
                        val ok = SubtitleStore.deleteFont(context, name)
                        val cur = OverlayController.instance?.style ?: SubtitleStore.loadStyle(context)
                        if (cur.fontName == name) {
                            val updated = cur.copy(fontName = "")
                            OverlayController.instance?.updateStyle(updated) ?: SubtitleStore.saveStyle(context, updated)
                        }
                        sendJson(out, JSONObject().put("ok", ok))
                    }
                    method == "POST" && path == "/api/play" -> {
                        val body = readBodyJson(input, contentLength)
                        val name = body.optString("name")
                        val startMs = if (body.optBoolean("resume", false)) {
                            SubtitleStore.getSavedPositionMs(context, name)
                        } else {
                            body.optLong("startMs", 0L)
                        }
                        val ok = OverlayController.instance?.loadAndStart(name, startMs) ?: false
                        sendJson(out, JSONObject().put("ok", ok))
                    }
                    method == "POST" && path == "/api/resume" -> {
                        val ok = OverlayController.instance?.resumeLast() ?: false
                        sendJson(out, JSONObject().put("ok", ok))
                    }
                    method == "POST" && path == "/api/toggle" -> {
                        val playing = OverlayController.instance?.togglePlayPause() ?: false
                        sendJson(out, JSONObject().put("ok", true).put("playing", playing))
                    }
                    method == "POST" && path == "/api/shift" -> {
                        val delta = readBodyJson(input, contentLength).optLong("deltaMs", 0L)
                        OverlayController.instance?.shiftByMs(delta)
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    method == "POST" && path == "/api/seek" -> {
                        val body = readBodyJson(input, contentLength)
                        val ms = if (body.has("ms")) {
                            body.optLong("ms", 0L)
                        } else {
                            SubtitleParser.parseTimeInput(body.optString("time", "")) ?: -1L
                        }
                        if (ms >= 0L) {
                            OverlayController.instance?.seekToMs(ms)
                            sendJson(out, JSONObject().put("ok", true))
                        } else {
                            sendJson(out, JSONObject().put("ok", false).put("error", "시간 형식을 확인하세요 (예: 01:23:45)"))
                        }
                    }
                    method == "POST" && path == "/api/stop" -> {
                        OverlayController.instance?.clearPlayback()
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    method == "POST" && path == "/api/delete" -> {
                        val name = readBodyJson(input, contentLength).optString("name")
                        val ok = SubtitleStore.deleteFile(context, name)
                        OverlayController.notifyChanged()
                        sendJson(out, JSONObject().put("ok", ok))
                    }
                    method == "POST" && path == "/api/style" -> {
                        val body = readBodyJson(input, contentLength)
                        val cur = OverlayController.instance?.style ?: SubtitleStore.loadStyle(context)
                        val updated = SubtitleStyle(
                            fontSizeSp = body.optDouble("fontSizeSp", cur.fontSizeSp.toDouble()).toFloat(),
                            bottomMarginPx = body.optInt("bottomMarginPx", cur.bottomMarginPx),
                            textColor = body.optString("textColor", cur.textColor),
                            textAlpha = body.optInt("textAlpha", cur.textAlpha).coerceIn(102, 255),
                            bgAlpha = body.optInt("bgAlpha", cur.bgAlpha),
                            fontName = if (body.has("fontName")) body.optString("fontName", "") else cur.fontName,
                            isBold = if (body.has("isBold")) body.optBoolean("isBold", true) else cur.isBold
                        )
                        OverlayController.instance?.updateStyle(updated) ?: SubtitleStore.saveStyle(context, updated)
                        sendJson(out, JSONObject().put("ok", true))
                    }
                    else -> {
                        sendResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Not found".toByteArray())
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun buildStateJson(): JSONObject {
        val svc = OverlayController.instance
        val style = svc?.style ?: SubtitleStore.loadStyle(context)
        val pos = svc?.getCurrentPositionMs() ?: 0L
        val lastFile = SubtitleStore.getLastFileName(context) ?: ""
        val lastSavedPos = if (lastFile.isNotEmpty()) SubtitleStore.getSavedPositionMs(context, lastFile) else 0L
        return JSONObject()
            .put("fileName", svc?.currentFileName ?: "")
            .put("playing", svc?.isPlaying ?: false)
            .put("visible", svc?.isOverlayVisible ?: false)
            .put("posMs", pos)
            .put("posText", SubtitleParser.formatMs(pos))
            .put("cueCount", svc?.cues?.size ?: 0)
            .put("currentText", svc?.lastRenderedText ?: "")
            .put("fontSizeSp", style.fontSizeSp.toDouble())
            .put("bottomMarginPx", style.bottomMarginPx)
            .put("textColor", style.textColor)
            .put("textAlpha", style.textAlpha)
            .put("bgAlpha", style.bgAlpha)
            .put("fontName", style.fontName)
            .put("isBold", style.isBold)
            .put("lastFileName", lastFile)
            .put("lastSavedPosMs", lastSavedPos)
            .put("lastSavedPosText", SubtitleParser.formatMs(lastSavedPos))
    }

    private fun buildFilesJson(): JSONObject {
        val arr = JSONArray()
        for (f in SubtitleStore.listFiles(context)) {
            val savedPos = SubtitleStore.getSavedPositionMs(context, f.name)
            val playedAt = SubtitleStore.getLastPlayedAt(context, f.name)
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("size", f.length())
                    .put("lastPlayed", playedAt)
                    .put("modified", f.lastModified())
                    .put("savedPosMs", savedPos)
                    .put("savedPosText", SubtitleParser.formatMs(savedPos))
            )
        }
        return JSONObject().put("files", arr)
    }

    private fun buildFontsJson(): JSONObject {
        val arr = JSONArray()
        for (f in SubtitleStore.listFonts(context)) {
            arr.put(JSONObject().put("name", f.name).put("size", f.length()))
        }
        return JSONObject().put("fonts", arr)
    }

    private fun buildSearchJson(q: String): JSONObject {
        val arr = JSONArray()
        val matches = OverlayController.instance?.searchCues(q, 35) ?: emptyList()
        for ((idx, cue) in matches) {
            arr.put(
                JSONObject()
                    .put("index", idx + 1)
                    .put("startMs", cue.startMs)
                    .put("time", SubtitleParser.formatMs(cue.startMs))
                    .put("text", cue.text)
            )
        }
        return JSONObject().put("items", arr)
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else String(baos.toByteArray(), Charsets.ISO_8859_1)
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val result = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val r = input.read(result, readTotal, length - readTotal)
            if (r <= 0) break
            readTotal += r
        }
        return if (readTotal == length) result else result.copyOf(readTotal)
    }

    private fun readBodyJson(input: BufferedInputStream, length: Int): JSONObject {
        val bytes = readExactBytes(input, length)
        if (bytes.isEmpty()) return JSONObject()
        return try {
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            val idx = pair.indexOf("=")
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun extractBoundary(contentType: String): String? {
        val idx = contentType.indexOf("boundary=")
        if (idx == -1) return null
        return contentType.substring(idx + 9).trim().trim('"').substringBefore(";")
    }

    private fun extractMultipartFile(body: ByteArray, boundary: String): Pair<String, ByteArray>? {
        val marker = ("--$boundary").toByteArray(Charsets.ISO_8859_1)
        val headerEndMarker = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        var pos = indexOfBytes(body, marker, 0)
        while (pos >= 0) {
            val partStart = pos + marker.size
            if (partStart + 2 <= body.size && body[partStart] == '-'.code.toByte() && body[partStart + 1] == '-'.code.toByte()) {
                break
            }
            val dataStartBase = if (partStart + 2 <= body.size && body[partStart] == '\r'.code.toByte()) partStart + 2 else partStart
            val headerEnd = indexOfBytes(body, headerEndMarker, dataStartBase)
            if (headerEnd == -1) break
            val headerText = String(body, dataStartBase, headerEnd - dataStartBase, Charsets.UTF_8)
            val contentStart = headerEnd + 4
            val nextBoundary = indexOfBytes(body, marker, contentStart)
            if (nextBoundary == -1) break
            var contentEnd = nextBoundary
            if (contentEnd >= 2 && body[contentEnd - 2] == '\r'.code.toByte() && body[contentEnd - 1] == '\n'.code.toByte()) {
                contentEnd -= 2
            }
            val nameMatch = Regex("filename=\"([^\"]+)\"").find(headerText)
            if (nameMatch != null) {
                val fileName = nameMatch.groupValues[1]
                val fileBytes = body.copyOfRange(contentStart, maxOf(contentStart, contentEnd))
                return fileName to fileBytes
            }
            pos = nextBoundary
        }
        return null
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        if (needle.isEmpty() || from >= haystack.size) return -1
        val limit = haystack.size - needle.size
        for (i in from..limit) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
        }
        return -1
    }

    private fun sendJson(out: OutputStream, json: JSONObject) {
        sendResponse(out, "200 OK", "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        out.write(header)
        out.write(body)
        out.flush()
    }

    companion object {
        fun getLocalIpAddress(context: Context): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress ?: continue
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val ip = wm.connectionInfo.ipAddress
                "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
            } catch (_: Exception) {
                "127.0.0.1"
            }
        }
    }

    private fun buildHtml(): String {
        return """
<!doctype html>
<html lang="ko">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>TCL HDMI 자막 리모컨</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;padding:16px;font-family:-apple-system,BlinkMacSystemFont,'Noto Sans KR',sans-serif;background:#0f172a;color:#f8fafc}
  h1{font-size:20px;margin:0 0 12px}
  .card{background:#1e293b;border-radius:14px;padding:14px;margin-bottom:14px}
  .title{font-size:14px;color:#93c5fd;font-weight:700;margin-bottom:10px}
  .now{font-size:16px;font-weight:700;margin-bottom:4px;word-break:break-all}
  .sub{font-size:14px;color:#cbd5e1;min-height:22px;white-space:pre-line}
  .time{font-size:28px;font-weight:800;color:#fde047;margin:6px 0 10px;font-variant-numeric:tabular-nums}
  .row{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:8px}
  button{flex:1;min-width:60px;padding:12px 10px;border:none;border-radius:10px;background:#334155;color:#fff;font-size:15px;font-weight:700}
  button.primary{background:#2563eb}
  button.active{background:#16a34a}
  button.danger{background:#dc2626}
  button.yellow{background:#ca8a04}
  input[type=text],input[type=file]{width:100%;padding:11px;border-radius:10px;border:1px solid #475569;background:#0f172a;color:#fff;font-size:15px;margin-bottom:8px}
  .file-item{display:flex;align-items:center;gap:8px;padding:10px 0;border-bottom:1px solid #334155}
  .file-item:last-child{border-bottom:none}
  .file-name{flex:1;font-size:14px;word-break:break-all}
  .file-item button{flex:0 0 auto;padding:8px 12px;font-size:13px;min-width:0}
  .cue{padding:9px;border-radius:8px;background:#0f172a;margin-bottom:6px;cursor:pointer}
  .cue .ct{color:#fde047;font-size:12px;font-weight:700}
  .cue .tx{font-size:14px;margin-top:2px;white-space:pre-line}
  label{font-size:13px;color:#cbd5e1;display:block;margin:8px 0 4px}
  input[type=range]{width:100%}
  .colors button{padding:9px;font-size:13px}
  .msg{font-size:13px;color:#6ee7b7;margin-top:6px}
</style>
</head>
<body>
  <h1>HDMI 자막 리모컨 v2.4</h1>

  <div class="card">
    <div class="title">현재 재생 중</div>
    <div class="now" id="fileName">선택된 자막 없음</div>
    <div class="time" id="posText">00:00:00</div>
    <div class="sub" id="curText">-</div>
    <div id="resumeWrap" style="display:none;margin-top:10px">
      <button class="active" style="width:100%" id="resumeBtn" onclick="resumeLast()">▶ 이어보기</button>
    </div>
    <div class="row" style="margin-top:10px">
      <button class="primary" id="toggleBtn" onclick="togglePlay()">▶ 재생 / 일시정지</button>
      <button class="danger" onclick="stopSub()">자막 끄기</button>
    </div>
    <div class="row">
      <button onclick="shift(-5000)">-5초</button>
      <button onclick="shift(-500)">-0.5초</button>
      <button onclick="shift(500)">+0.5초</button>
      <button onclick="shift(5000)">+5초</button>
    </div>
    <div class="row">
      <button onclick="shift(-100)">-0.1초 (미세)</button>
      <button onclick="shift(100)">+0.1초 (미세)</button>
    </div>
  </div>

  <div class="card">
    <div class="title">싱크 다시 맞추기 (시간 / 대사)</div>
    <div class="row">
      <input type="text" id="timeInput" placeholder="예: 00:42:10 또는 42:10" style="flex:2;margin-bottom:0">
      <button class="yellow" style="flex:1" onclick="jumpTime()">이동</button>
    </div>
    <div class="row" style="margin-top:10px">
      <input type="text" id="searchInput" placeholder="방금 들은 대사 검색 (비우면 현재 근처)" style="flex:2;margin-bottom:0">
      <button class="primary" style="flex:1" onclick="searchCues()">대사 보기</button>
    </div>
    <div id="cueList" style="margin-top:8px"></div>
  </div>

  <div class="card">
    <div class="title">휴대폰에서 자막 올리기 (SRT · SMI · VTT)</div>
    <input type="file" id="fileInput" accept=".srt,.smi,.sami,.vtt,text/plain">
    <button class="primary" style="width:100%" onclick="uploadFile()">TV에 자막 업로드</button>
    <div class="msg" id="uploadMsg"></div>
  </div>

  <div class="card">
    <div class="title">TV 자막 보관함</div>
    <input type="text" id="fileSearch" placeholder="자막 파일 이름 검색" oninput="renderFiles()">
    <div class="row">
      <button id="sortRecentBtn" class="active" onclick="setSort('recent')">최근 본 순</button>
      <button id="sortNameBtn" onclick="setSort('name')">이름 순</button>
    </div>
    <div id="fileList">불러오는 중...</div>
  </div>

  <div class="card">
    <div class="title">폰트 관리 (맑은 고딕 · DX영화자막 등 .ttf / .otf)</div>
    <input type="file" id="fontInput" accept=".ttf,.otf">
    <button class="primary" style="width:100%" onclick="uploadFont()">TV에 폰트 업로드</button>
    <div class="msg" id="fontMsg"></div>
    <div id="fontList" style="margin-top:10px">불러오는 중...</div>
  </div>

  <div class="card">
    <div class="title">자막 스타일 설정</div>
    <label>글자 크기: <span id="sizeVal">30</span></label>
    <input type="range" id="sizeRange" min="18" max="52" step="1" onchange="saveStyle()">
    <label>글자 밝기 (야간 눈부심 방지): <span id="alphaVal">100</span>%</label>
    <input type="range" id="alphaRange" min="40" max="100" step="5" onchange="saveStyle()">
    <label>아래쪽 여백(위치): <span id="posVal">72</span>px</label>
    <input type="range" id="posRange" min="20" max="260" step="4" onchange="saveStyle()">
    <label>배경 진하기 (0이면 깔끔한 극장 자막): <span id="bgVal">175</span></label>
    <input type="range" id="bgRange" min="0" max="230" step="15" onchange="saveStyle()">
    <div class="row" style="margin-top:8px">
      <button id="boldNormalBtn" onclick="setBold(false)">보통 굵기</button>
      <button id="boldHeavyBtn" onclick="setBold(true)">굵게</button>
    </div>
    <div class="row">
      <button class="yellow" onclick="cinemaPreset()">극장 느낌 (배경 없음)</button>
      <button onclick="nightPreset()">야간 눈부심 방지 모드</button>
    </div>
    <label>글자 색상 · 밝기 톤</label>
    <div class="row colors">
      <button onclick="setColor('#FFFFFF')">흰색</button>
      <button style="color:#dcdcdc" onclick="setColor('#DCDCDC')">영화관 회색</button>
      <button style="color:#b0b0b0" onclick="setColor('#B0B0B0')">야간 다크</button>
    </div>
    <div class="row colors">
      <button style="color:#fde047" onclick="setColor('#FDE047')">노란색</button>
      <button style="color:#7dd3fc" onclick="setColor('#7DD3FC')">하늘색</button>
      <button style="color:#86efac" onclick="setColor('#86EFAC')">연두색</button>
    </div>
  </div>

<script>
let curColor = '#FFFFFF';
let curAlpha = 255;
let curFont = '';
let curBold = true;
let styleInit = false;
let cachedFiles = [];
let sortMode = 'recent';

async function post(url, body){
  const r = await fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body||{})});
  return r.json();
}
async function refreshState(){
  try{
    const s = await (await fetch('/api/state')).json();
    document.getElementById('fileName').textContent = s.fileName || '선택된 자막 없음';
    document.getElementById('posText').textContent = s.posText;
    document.getElementById('curText').textContent = s.currentText || (s.fileName ? '(대사 대기 중)' : '-');
    document.getElementById('toggleBtn').textContent = s.playing ? '⏸ 자막 일시정지' : '▶ 자막 재생';
    const rw = document.getElementById('resumeWrap');
    if(!s.visible && s.lastFileName && s.lastSavedPosMs >= 3000){
      rw.style.display = 'block';
      document.getElementById('resumeBtn').textContent = '▶ 이어보기: ' + s.lastFileName + ' (' + s.lastSavedPosText + ')';
    } else {
      rw.style.display = 'none';
    }
    curColor = s.textColor || '#FFFFFF';
    curAlpha = typeof s.textAlpha === 'number' ? s.textAlpha : 255;
    curFont = s.fontName || '';
    curBold = s.isBold !== false;
    document.getElementById('boldNormalBtn').className = curBold ? '' : 'active';
    document.getElementById('boldHeavyBtn').className = curBold ? 'active' : '';
    if(!styleInit){
      document.getElementById('sizeRange').value = s.fontSizeSp;
      document.getElementById('sizeVal').textContent = Math.round(s.fontSizeSp);
      const pct = Math.round((curAlpha / 255) * 100 / 5) * 5;
      document.getElementById('alphaRange').value = Math.min(100, Math.max(40, pct));
      document.getElementById('alphaVal').textContent = Math.min(100, Math.max(40, pct));
      document.getElementById('posRange').value = s.bottomMarginPx;
      document.getElementById('posVal').textContent = s.bottomMarginPx;
      document.getElementById('bgRange').value = s.bgAlpha;
      document.getElementById('bgVal').textContent = s.bgAlpha;
      styleInit = true;
    }
  }catch(e){}
}
function setSort(mode){
  sortMode = mode;
  document.getElementById('sortRecentBtn').className = mode === 'recent' ? 'active' : '';
  document.getElementById('sortNameBtn').className = mode === 'name' ? 'active' : '';
  renderFiles();
}
function renderFiles(){
  const el = document.getElementById('fileList');
  const q = (document.getElementById('fileSearch').value || '').trim().toLowerCase();
  let list = cachedFiles.slice();
  if(q){
    list = list.filter(f => f.name.toLowerCase().includes(q));
  }
  if(sortMode === 'name'){
    list.sort((a,b) => a.name.toLowerCase().localeCompare(b.name.toLowerCase()));
  } else {
    list.sort((a,b) => ((b.lastPlayed||0) - (a.lastPlayed||0)) || ((b.modified||0) - (a.modified||0)));
  }
  if(!list.length){
    el.innerHTML = '<div class="sub">' + (q ? '검색 결과가 없습니다' : '아직 올린 자막이 없습니다') + '</div>';
    return;
  }
  el.innerHTML = list.map(f => {
    const canResume = (f.savedPosMs || 0) >= 3000;
    const badge = canResume ? ' <span style="color:#fde047;font-size:12px">[' + esc(f.savedPosText) + ']</span>' : '';
    const rbtn = canResume ? '<button class="active" onclick="playFile(\''+escJs(f.name)+'\',true)">이어보기</button>' : '';
    return '<div class="file-item"><div class="file-name">'+esc(f.name)+badge+'</div>'+
      rbtn+
      '<button class="primary" onclick="playFile(\''+escJs(f.name)+'\',false)">처음부터</button>'+
      '<button class="danger" onclick="delFile(\''+escJs(f.name)+'\')">삭제</button></div>';
  }).join('');
}
async function loadFiles(){
  const d = await (await fetch('/api/files')).json();
  cachedFiles = d.files || [];
  renderFiles();
}
async function loadFonts(){
  const d = await (await fetch('/api/fonts')).json();
  const el = document.getElementById('fontList');
  let html = '<div class="file-item"><div class="file-name">기본 시스템 글꼴</div>'+
    '<button class="'+(curFont===''?'active':'primary')+'" onclick="selectFont(\'\')">'+(curFont===''?'사용 중':'선택')+'</button></div>';
  html += d.fonts.map(f => {
    const active = curFont === f.name;
    return '<div class="file-item"><div class="file-name">'+esc(f.name)+'</div>'+
      '<button class="'+(active?'active':'primary')+'" onclick="selectFont(\''+escJs(f.name)+'\')">'+(active?'사용 중':'선택')+'</button>'+
      '<button class="danger" onclick="delFont(\''+escJs(f.name)+'\')">삭제</button></div>';
  }).join('');
  el.innerHTML = html;
}
async function uploadFile(){
  const inp = document.getElementById('fileInput');
  const msg = document.getElementById('uploadMsg');
  if(!inp.files.length){ msg.textContent = '파일을 먼저 선택하세요'; return; }
  const fd = new FormData();
  fd.append('file', inp.files[0]);
  msg.textContent = '업로드 중...';
  const r = await (await fetch('/api/upload',{method:'POST',body:fd})).json();
  if(r.ok){ msg.textContent = '완료: '+r.name; inp.value=''; loadFiles(); }
  else { msg.textContent = '실패: '+(r.error||''); }
}
async function uploadFont(){
  const inp = document.getElementById('fontInput');
  const msg = document.getElementById('fontMsg');
  if(!inp.files.length){ msg.textContent = '폰트 파일을 먼저 선택하세요'; return; }
  const fd = new FormData();
  fd.append('file', inp.files[0]);
  msg.textContent = '폰트 업로드 중... (파일 크기에 따라 몇 초 걸려요)';
  const r = await (await fetch('/api/upload_font',{method:'POST',body:fd})).json();
  if(r.ok){ curFont = r.name; msg.textContent = '적용 완료: '+r.name; inp.value=''; loadFonts(); }
  else { msg.textContent = '실패: '+(r.error||''); }
}
async function selectFont(name){
  curFont = name;
  await post('/api/style',{fontName:name});
  loadFonts();
}
async function delFont(name){
  if(!confirm(name+' 폰트를 삭제할까요?')) return;
  await post('/api/delete_font',{name:name});
  if(curFont === name) curFont = '';
  loadFonts();
}
async function resumeLast(){ await post('/api/resume'); refreshState(); loadFiles(); searchCues(); }
async function playFile(n, resume){ await post('/api/play',{name:n,resume:!!resume}); refreshState(); loadFiles(); searchCues(); }
async function delFile(n){ if(!confirm(n+' 삭제할까요?')) return; await post('/api/delete',{name:n}); loadFiles(); }
async function togglePlay(){ await post('/api/toggle'); refreshState(); loadFiles(); }
async function shift(ms){ await post('/api/shift',{deltaMs:ms}); refreshState(); }
async function stopSub(){ await post('/api/stop'); refreshState(); loadFiles(); }
async function jumpTime(){
  const v = document.getElementById('timeInput').value.trim();
  if(!v) return;
  const r = await post('/api/seek',{time:v});
  if(!r.ok) alert(r.error);
  refreshState();
}
async function searchCues(){
  const q = document.getElementById('searchInput').value.trim();
  const d = await (await fetch('/api/search?q='+encodeURIComponent(q))).json();
  const el = document.getElementById('cueList');
  if(!d.items.length){ el.innerHTML = '<div class="sub">검색 결과가 없습니다</div>'; return; }
  el.innerHTML = d.items.map(c =>
    '<div class="cue" onclick="seekMs('+c.startMs+')"><div class="ct">#'+c.index+' · '+c.time+'</div><div class="tx">'+esc(c.text)+'</div></div>'
  ).join('');
}
async function seekMs(ms){ await post('/api/seek',{ms:ms}); refreshState(); }
function setColor(c){ curColor = c; saveStyle(); }
function setBold(b){ curBold = b; saveStyle(); refreshState(); }
function cinemaPreset(){
  document.getElementById('bgRange').value = 0;
  document.getElementById('bgVal').textContent = 0;
  curBold = false;
  saveStyle();
  refreshState();
}
function nightPreset(){
  document.getElementById('bgRange').value = 0;
  document.getElementById('bgVal').textContent = 0;
  document.getElementById('alphaRange').value = 85;
  document.getElementById('alphaVal').textContent = 85;
  curColor = '#DCDCDC';
  curBold = false;
  saveStyle();
  refreshState();
}
async function saveStyle(){
  const sz = parseFloat(document.getElementById('sizeRange').value);
  const pct = parseInt(document.getElementById('alphaRange').value,10);
  const alpha = Math.round(Math.min(100, Math.max(40, pct)) * 2.55);
  const mg = parseInt(document.getElementById('posRange').value,10);
  const bg = parseInt(document.getElementById('bgRange').value,10);
  curAlpha = alpha;
  document.getElementById('sizeVal').textContent = Math.round(sz);
  document.getElementById('alphaVal').textContent = pct;
  document.getElementById('posVal').textContent = mg;
  document.getElementById('bgVal').textContent = bg;
  await post('/api/style',{fontSizeSp:sz,textAlpha:alpha,bottomMarginPx:mg,bgAlpha:bg,textColor:curColor,fontName:curFont,isBold:curBold});
}
function esc(s){ return s.replace(/[&<>"']/g,m=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[m])); }
function escJs(s){ return s.replace(/\\/g,'\\\\').replace(/'/g,"\\'"); }
refreshState().then(()=>loadFonts()); loadFiles(); setInterval(refreshState, 800);
</script>
</body>
</html>
        """.trimIndent()
    }
}
