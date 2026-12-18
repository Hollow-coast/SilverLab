package com.silverlab.film

import android.app.Activity
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.*
import android.widget.Button
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Debug-only, operator-triggered, fixed-exposure Camera2 pairs. */
class SensorLab : Activity() {
    @Volatile private var active = false
    override fun onPause() { active = false; super.onPause() }
    override fun onResume() { super.onResume(); active = true }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val button = Button(this)
        setContentView(button)
        val iso = intent.getIntExtra("iso", 100)
        val us = intent.getIntExtra("us", 10000)
        val pairs = intent.getIntExtra("pairs", 2)
        val id = "0"
        val cm = getSystemService(CameraManager::class.java)
        val c = cm.getCameraCharacteristics(id)
        val size = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong()*it.height }
        val range = c[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
        button.text = "RAW $id $size ISO $iso ($range) $us µs\nСнять $pairs пар · 100 ms"
        button.setOnClickListener {
            button.isEnabled = false
            val dir = File(filesDir, "ptc-${System.currentTimeMillis()}")
            Thread {
                val result = runCatching {
                    require(pairs in 1..8 && iso in range && us in 100..500000)
                    check(dir.mkdir())
                    collect(cm, id, c, size, dir, iso, us*1000L, pairs)
                    "OK ${dir.name}"
                }.getOrElse { android.util.Log.e("SensorLab","Capture",it); it.toString() }
                runOnUiThread { button.text = result }
            }.start()
        }
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("MissingPermission")
    private fun collect(cm: CameraManager, id: String, c: CameraCharacteristics,
                        size: android.util.Size, dir: File, iso: Int, ns: Long, pairs: Int) {
        val thread = HandlerThread("ptc").apply { start() }
        val h = Handler(thread.looper)
        val devices = LinkedBlockingQueue<CameraDevice>()
        val sessions = LinkedBlockingQueue<CameraCaptureSession>()
        val images = LinkedBlockingQueue<Image>()
        val results = LinkedBlockingQueue<TotalCaptureResult>()
        val reader = ImageReader.newInstance(size.width,size.height,ImageFormat.RAW_SENSOR,3)
        try {
            reader.setOnImageAvailableListener({ it.acquireNextImage()?.let(images::add) },h)
            cm.openCamera(id,object: CameraDevice.StateCallback(){
                override fun onOpened(d:CameraDevice) { if(active) devices.add(d) else d.close() }
                override fun onDisconnected(d:CameraDevice) = d.close()
                override fun onError(d:CameraDevice,e:Int) = d.close()
            },h)
            checkNotNull(devices.poll(6,TimeUnit.SECONDS)){"open"}.use { device ->
                device.createCaptureSession(listOf(reader.surface),object: CameraCaptureSession.StateCallback(){
                    override fun onConfigured(s:CameraCaptureSession) { sessions.add(s) }
                    override fun onConfigureFailed(s:CameraCaptureSession) = s.close()
                },h)
                val session = checkNotNull(sessions.poll(6,TimeUnit.SECONDS)){"session"}
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_MODE,0)
                    set(CaptureRequest.CONTROL_AE_MODE,0)
                    set(CaptureRequest.SENSOR_SENSITIVITY,iso)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME,ns)
                    set(CaptureRequest.SENSOR_FRAME_DURATION,maxOf(ns,100_000_000L))
                    set(CaptureRequest.LENS_FOCUS_DISTANCE,0f)
                    set(CaptureRequest.NOISE_REDUCTION_MODE,0)
                    set(CaptureRequest.EDGE_MODE,0)
                    set(CaptureRequest.SHADING_MODE,0)
                    set(CaptureRequest.HOT_PIXEL_MODE,0)
                    set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST,100)
                }.build()
                val cb = object:CameraCaptureSession.CaptureCallback(){
                    override fun onCaptureCompleted(s:CameraCaptureSession,q:CaptureRequest,r:TotalCaptureResult) { results.add(r) }
                }
                val log = File(dir,"metadata.tsv")
                log.writeText("frame\ttimestamp\tmodule\tiso\tns\tboost\tnr\tedge\tshade\thot\tblack\twhite\tcfa\tnoise\n")
                repeat(2+pairs*2) { i ->
                    check(active)
                    if (i%2 == 0) session.captureBurst(listOf(req,req),cb,h)
                    val r = checkNotNull(results.poll(6,TimeUnit.SECONDS)){"result"}
                    checkNotNull(images.poll(6,TimeUnit.SECONDS)){"image"}.use { image ->
                        check(image.timestamp == r[CaptureResult.SENSOR_TIMESTAMP])
                        if(i>=2) {
                            val row = listOf(i-2,image.timestamp,r[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID] ?: id,
                                r[CaptureResult.SENSOR_SENSITIVITY],r[CaptureResult.SENSOR_EXPOSURE_TIME],
                                r[CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST],r[CaptureResult.NOISE_REDUCTION_MODE],
                                r[CaptureResult.EDGE_MODE],r[CaptureResult.SHADING_MODE],r[CaptureResult.HOT_PIXEL_MODE],
                                r[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL]?.contentToString(),
                                r[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL],c[CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT],
                                r[CaptureResult.SENSOR_NOISE_PROFILE]?.contentToString())
                            log.appendText(row.joinToString("\t")+"\n")
                            DngCreator(c,r).use { writer ->
                                File(dir,"${i-2}.dng").outputStream().use { writer.writeImage(it,image) }
                            }
                        }
                    }
                }
                File(dir,"complete").createNewFile()
            }
        } finally { reader.close(); thread.quitSafely() }
    }
}
