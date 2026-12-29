package org.prooftray.app.camera

import java.io.IOException

internal class CameraOutputException(message: String, cause: Throwable? = null) : IOException(message, cause)
internal class UnsupportedCameraImage(message: String) : IOException(message)
