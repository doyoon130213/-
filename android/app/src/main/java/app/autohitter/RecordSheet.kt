package app.autohitter

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 마지막 공 기록을 한 장짜리 그림(프레임을 시간 순으로 바둑판처럼)으로 만들어 사진첩에 저장한다.
 * 칸마다: 탭 시각 기준 시간(ms), 공으로 본 것(초록 원), 공 후보(회색 원), 노란 원(노랑), 목표(주황 +), 스트라이크 존(보라 네모),
 * 예측한 궤적(하늘색 선, 끝 = 도착 자리), 아직 안 친 이유(아래 글씨), 탭(빨간 테두리).
 */
object RecordSheet {
    fun render(shots: List<Recorder.Shot>, header: List<String>): Bitmap {
        val pl = SheetPlan(shots, header.size)
        val bmp = Bitmap.createBitmap(pl.width, pl.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF101418.toInt())

        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 26f }
        header.forEachIndexed { i, s -> c.drawText(s, 12f, 40f + i * 34, text) }

        val img = Paint(Paint.FILTER_BITMAP_FLAG)
        val stroke = { col: Int, wdt: Float -> Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = col; strokeWidth = wdt } }
        val pCand = stroke(0xFF9AA4AE.toInt(), 1.5f)
        val pBall = stroke(0xFF3DFF7A.toInt(), 3f)
        val pRaw = stroke(0xFFFFE033.toInt(), 2.5f)
        val pRawG = stroke(0xFF7CFF4D.toInt(), 2.5f)
        val pTgt = stroke(0xFFFF9A2E.toInt(), 2.5f)
        val pTgtG = stroke(0xFF2EFF6A.toInt(), 2.5f) // 초록 원(볼)
        val pTap = stroke(0xFFFF3B3B.toInt(), 6f)
        val pZone = stroke(0xFFC04DFF.toInt(), 2f)
        val pPath = stroke(0xFF36D7FF.toInt(), 2.5f)
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 22f }
        val noteBg = Paint().apply { color = 0xB0000000.toInt() }

        for ((i, s) in pl.sel.withIndex()) {
            val x0 = pl.tileX(i)
            val y0 = pl.tileY(i)
            // 0xAABBGGRR → 0xAARRGGBB
            val argb = IntArray(s.px.size)
            for (k in s.px.indices) {
                val v = s.px[k]
                argb[k] = (0xFF shl 24) or ((v and 0xFF) shl 16) or (v and 0xFF00) or ((v shr 16) and 0xFF)
            }
            val tile = Bitmap.createBitmap(argb, s.w, s.h, Bitmap.Config.ARGB_8888)
            c.drawBitmap(tile, null, RectF(x0, y0, x0 + s.w * pl.scale, y0 + s.h * pl.scale), img)
            tile.recycle()
            c.save()
            c.clipRect(x0, y0, x0 + pl.tw, y0 + pl.th)
            s.zone?.let { z -> c.drawRect(pl.sx(i, s, z.l), pl.sy(i, s, z.t), pl.sx(i, s, z.r), pl.sy(i, s, z.b), pZone) }
            for (b in s.cands) c.drawCircle(pl.sx(i, s, b.x), pl.sy(i, s, b.y), pl.sr(s, b.r) + 3, pCand)
            s.raw?.let { c.drawCircle(pl.sx(i, s, it.x), pl.sy(i, s, it.y), pl.sr(s, it.r), if (it.green) pRawG else pRaw) }
            s.target?.let {
                val x = pl.sx(i, s, it.x); val y = pl.sy(i, s, it.y); val d = 10f
                val pt = if (it.green) pTgtG else pTgt
                c.drawLine(x - d, y, x + d, y, pt); c.drawLine(x, y - d, x, y + d, pt)
            }
            s.path?.let { p ->
                for (k in 0 until p.size / 2 - 1) {
                    c.drawLine(pl.sx(i, s, p[k * 2]), pl.sy(i, s, p[k * 2 + 1]), pl.sx(i, s, p[k * 2 + 2]), pl.sy(i, s, p[k * 2 + 3]), pPath)
                }
                if (p.size >= 2) c.drawCircle(pl.sx(i, s, p[p.size - 2]), pl.sy(i, s, p[p.size - 1]), 5f, pPath)
            }
            s.ball?.let { c.drawCircle(pl.sx(i, s, it.x), pl.sy(i, s, it.y), pl.sr(s, it.r) + 5, pBall) }
            if (s.note.isNotEmpty()) {
                c.drawRect(x0, y0 + pl.th - 30, x0 + small.measureText(s.note) + 12, y0 + pl.th, noteBg)
                c.drawText(s.note, x0 + 6, y0 + pl.th - 8, small)
            }
            c.restore()
            if (s === pl.tapShot) c.drawRect(x0 + 3, y0 + 3, x0 + pl.tw - 3, y0 + pl.th - 3, pTap)
            c.drawText(pl.label(s), x0 + 4, y0 - 8, small)
        }
        return bmp
    }

    /** 사진첩(Pictures/AutoHitter)에 저장하고 어디에 있는지 돌려준다. */
    fun save(ctx: Context, bmp: Bitmap): String {
        val name = "autohitter_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AutoHitter")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val cr = ctx.contentResolver
            val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: throw IOException("insert")
            cr.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) } ?: throw IOException("open")
            v.clear()
            v.put(MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, v, null, null)
            return "사진첩 › AutoHitter"
        }
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: ctx.filesDir
        val f = File(dir, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        return f.absolutePath
    }
}
