package com.nobi.scan.cv

import android.util.Log
import org.opencv.android.OpenCVLoader

internal object OpenCvRuntime {
    val available by lazy {
        try {
            OpenCVLoader.initLocal()
        } catch (exception: LinkageError) {
            Log.w("NobiScan", "OpenCV unavailable", exception)
            false
        }
    }
}
