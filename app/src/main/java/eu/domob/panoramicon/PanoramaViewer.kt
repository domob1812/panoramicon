/*
 * Panoramicon - Spherical panorama viewer
 * Copyright (C) 2025-2026 Daniel Kraft <d@domob.eu>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>>.
 */

package eu.domob.panoramicon

import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.RelativeLayout

import com.panoramagl.*

class PanoramaViewer(
    private val context: Context,
    private val container: RelativeLayout,
    private val onSingleTap: () -> Unit
) : SensorEventListener {

    private val plManager: PLManager
    private val sensorManager: SensorManager
    private val rotationSensor: Sensor?
    private val gestureDetector: GestureDetector

    private var yawOffset: Float = 0f
    private var isYawOffsetInitialized = false
    private var currentRotationMatrix: FloatArray? = null
    private var lastRotationVector: FloatArray? = null
    private var manualBase: FloatArray? = null
    private var manualMode = false
    private var manualArc: FloatArray = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    /** Last up direction (degrees, in device coordinates) seen when
     *  the phone was not flat.  Used for levelling while flat, when
     *  the projection of sky-up onto the screen plane is too small
     *  to define an up direction.  Initialised to screen-up in
     *  portrait mode (device +y, 90 degrees). */
    private var lastGoodUpDeg = 90f

    private companion object {
        /** Furthest the centre of view may be panned from the equator.
         *  Set to the levelling-disable boundary (below): panning
         *  never enters the region where levelling is disabled, so
         *  there is no unlevelled roll to snap back when leaving
         *  it. */
        const val MAX_LATITUDE_DEG = 70f

        /** Centre latitude beyond which horizon levelling is
         *  disabled: within 20 degrees of a panorama pole, where
         *  the direction from the centre toward the zenith is too
         *  ill-conditioned to level against.  Panning is clamped
         *  to [MAX_LATITUDE_DEG], so this only guards a centre
         *  that starts beyond the limit (e.g. from the sensor
         *  orientation on entering manual mode) until it is panned
         *  back inside. */
        const val POLE_DISABLE_LATITUDE_DEG = 70f
    }

    private var lastArcballVector: FloatArray? = null
    private var swipeStartArcballVector: FloatArray? = null
    private var swipeStartTime = 0L
    private var isScrolling = false
    private var wasMultiTouch = false
    private var wasInertiaActiveOnTouch = false
    private val inertiaHandler = Handler(Looper.getMainLooper())
    private var inertiaRunnable: Runnable? = null
    private var inertiaAxis: FloatArray? = null
    private var inertiaAngle = 0f
    /** True once inertia has hit the latitude clamp and been
     *  converted to rotation about the panorama pole (see
     *  [startInertia]). */
    private var inertiaPoleMode = false

    init {
        plManager = PLManager(context).apply {
            setContentView(container)
            onCreate()
            stopSensorialRotation()
            setZoomEnabled(true)
            setScrollingEnabled(false)
        }

        sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!wasInertiaActiveOnTouch) {
                    onSingleTap()
                }
                return true
            }

            override fun onDown(e: MotionEvent): Boolean {
                stopInertia()
                swipeStartTime = System.currentTimeMillis()
                isScrolling = false
                val arcball = arcballVector(e.x, e.y)
                lastArcballVector = arcball
                swipeStartArcballVector = arcball
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (wasMultiTouch) {
                    return false
                }

                val last = lastArcballVector ?: return true
                val current = arcballVector(e2.x, e2.y)

                isScrolling = true

                if (manualMode) {
                    val axisAngle = arcballAxisAngle(last, current)
                    val angleDeg = Math.toDegrees(axisAngle[3].toDouble()).toFloat()
                    if (angleDeg > 0f) {
                        rotateManualArc(floatArrayOf(axisAngle[0], axisAngle[1], axisAngle[2]), angleDeg)
                    }
                } else {
                    val pole = poleAxis() ?: return true
                    val angleRad = signedAngleAroundAxis(last, current, pole)
                    yawOffset -= Math.toDegrees(angleRad.toDouble()).toFloat()
                    yawOffset = normalizeYaw(yawOffset)
                    currentRotationMatrix?.let { applySensorRotation(it) }
                }

                lastArcballVector = current
                return true
            }
        })
        gestureDetector.setIsLongpressEnabled(false)
    }

    fun setImage(bitmap: Bitmap) {
        val panorama = PLSphericalPanorama()
        panorama.setImage(PLImage(bitmap, false))
        plManager.panorama = panorama

        val camera = plManager.camera as PLCamera
        camera.zoomFactor = 0.7f

        isYawOffsetInitialized = false
        yawOffset = 0f
        manualBase = null
        resetManualArc()

        if (manualMode) {
            manualBase = currentRotationMatrix?.copyOf()
            val last = lastRotationVector
            if (last != null) levelHorizon(last) else manualBase?.let { applySensorRotation(it) }
        }
    }

    fun setManualMode(enabled: Boolean) {
        if (manualMode == enabled) {
            return
        }
        manualMode = enabled
        if (enabled) {
            manualBase = currentRotationMatrix?.copyOf()
            resetManualArc()
            val last = lastRotationVector
            if (last != null) levelHorizon(last) else manualBase?.let { applySensorRotation(it) }
        } else {
            realignHorizon()
            manualBase = null
        }
    }

    private fun realignHorizon() {
        val fresh = currentRotationMatrix ?: return
        val rcam = (plManager.camera as? PLCamera)?.getRotationMatrix()

        if (rcam != null) {
            val y180 = FloatArray(16)
            Matrix.setRotateM(y180, 0, 180f, 0f, 1f, 0f)
            val xm90 = FloatArray(16)
            Matrix.setRotateM(xm90, 0, -90f, 1f, 0f, 0f)
            val y180Rcam = FloatArray(16)
            Matrix.multiplyMM(y180Rcam, 0, y180, 0, rcam, 0)
            val y180RcamXm90 = FloatArray(16)
            Matrix.multiplyMM(y180RcamXm90, 0, y180Rcam, 0, xm90, 0)
            val freshT = FloatArray(16)
            Matrix.transposeM(freshT, 0, fresh, 0)
            val m = FloatArray(16)
            Matrix.multiplyMM(m, 0, freshT, 0, y180RcamXm90, 0)
            val angle = Math.toDegrees(Math.atan2(m[1].toDouble(), m[0].toDouble())).toFloat()
            yawOffset = normalizeYaw(angle - 180f)
        }

        resetManualArc()
        applySensorRotation(fresh)
    }

    private fun deviceAzimuth(matrix: FloatArray): Float {
        val orientation = FloatArray(3)
        SensorManager.getOrientation(matrix, orientation)
        return Math.toDegrees(orientation[0].toDouble()).toFloat()
    }

    private fun normalizeYaw(deg: Float): Float {
        var result = deg % 360f
        if (result > 180f) {
            result -= 360f
        }
        if (result < -180f) {
            result += 360f
        }
        return result
    }

    fun onResume() {
        plManager.onResume()
        registerSensor()
    }

    fun onPause() {
        unregisterSensor()
        plManager.onPause()
    }

    private fun registerSensor() {
        rotationSensor?.also { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun unregisterSensor() {
        sensorManager.unregisterListener(this)
    }

    fun onDestroy() {
        plManager.onDestroy()
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            wasInertiaActiveOnTouch = (inertiaRunnable != null)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wasMultiTouch = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                wasMultiTouch = true
                stopInertia()
            }
        }

        if (event.pointerCount == 2) {
            plManager.onTouchEvent(event)
            return true
        }

        val gestureHandled = gestureDetector.onTouchEvent(event)

        if (event.actionMasked == MotionEvent.ACTION_UP && isScrolling) {
            val gestureDuration = System.currentTimeMillis() - swipeStartTime
            val start = swipeStartArcballVector
            val end = lastArcballVector
            if (start != null && end != null && gestureDuration < 300) {
                if (manualMode) {
                    val axisAngle = arcballAxisAngle(start, end)
                    val angleDeg = Math.toDegrees(axisAngle[3].toDouble()).toFloat()
                    if (angleDeg > 1f) {
                        startInertia(floatArrayOf(axisAngle[0], axisAngle[1], axisAngle[2]), angleDeg * 0.25f)
                    }
                } else {
                    val pole = poleAxis()
                    if (pole != null) {
                        val angleRad = signedAngleAroundAxis(start, end, pole)
                        val angleDeg = Math.toDegrees(angleRad.toDouble()).toFloat()
                        if (kotlin.math.abs(angleDeg) > 1f) {
                            startInertia(null, angleDeg * 0.25f)
                        }
                    }
                }
            }
        }

        return gestureHandled
    }

    private fun startInertia(axis: FloatArray?, angle: Float) {
        stopInertia()

        inertiaAxis = axis?.copyOf()
        inertiaAngle = angle
        inertiaPoleMode = false

        inertiaRunnable = object : Runnable {
            override fun run() {
                inertiaAngle *= 0.92f

                if (kotlin.math.abs(inertiaAngle) < 0.05f) {
                    stopInertia()
                    return
                }

                if (manualMode) {
                    val axis3 = inertiaAxis
                    if (axis3 != null) {
                        if (inertiaPoleMode) {
                            rotateManualArc(poleAxisInDeltaFrame() ?: return, inertiaAngle)
                        } else {
                            val base = manualBase
                            val delta = FloatArray(16)
                            Matrix.setRotateM(delta, 0, inertiaAngle, axis3[0], axis3[1], axis3[2])
                            if (base != null && !latitudeWithinLimit(base, delta)) {
                                // Hit the clamp: convert this tick's
                                // motion to its longitude change
                                // around the pole and spin only
                                // around the pole from here on.
                                // A pure pitch against the pole has
                                // no longitude change, so stop
                                // immediately instead of jittering
                                // through the remaining decay.
                                val longitudeDelta = longitudeDelta(base, delta)
                                if (kotlin.math.abs(longitudeDelta) < 0.05f) {
                                    stopInertia()
                                    return
                                }
                                inertiaPoleMode = true
                                inertiaAngle = longitudeDelta
                                rotateManualArc(poleAxisInDeltaFrame() ?: return, inertiaAngle)
                            } else {
                                rotateManualArc(axis3, inertiaAngle)
                            }
                        }
                    }
                } else {
                    yawOffset -= inertiaAngle
                    yawOffset = normalizeYaw(yawOffset)
                    currentRotationMatrix?.let { applySensorRotation(it) }
                }

                inertiaHandler.postDelayed(this, 16)
            }
        }
        inertiaHandler.postDelayed(inertiaRunnable!!, 16)
    }

    private fun stopInertia() {
        inertiaRunnable?.let {
            inertiaHandler.removeCallbacks(it)
            inertiaRunnable = null
        }
        inertiaAxis = null
        inertiaAngle = 0f
        inertiaPoleMode = false
    }

    /** Panorama-pole axis expressed in the delta frame (the frame
     *  of the next [rotateManualArc] delta), i.e. the current
     *  effective matrix applied to `(0, 1, 0)`.  Rotating about
     *  it changes only the longitude, preserving latitude. */
    private fun poleAxisInDeltaFrame(): FloatArray? {
        val base = manualBase ?: return null
        val effective = FloatArray(16)
        Matrix.multiplyMM(effective, 0, manualArc, 0, buildRotationMatrix(base), 0)
        return normalize(matVec3(effective, floatArrayOf(0f, 1f, 0f)))
    }

    /** Longitude change (degrees, in `(-180, 180]`) that applying
     *  [delta] would produce, from the current centre. */
    private fun longitudeDelta(base: FloatArray, delta: FloatArray): Float {
        val currentEffective = FloatArray(16)
        Matrix.multiplyMM(currentEffective, 0, manualArc, 0, buildRotationMatrix(base), 0)
        val candidate = FloatArray(16)
        Matrix.multiplyMM(candidate, 0, delta, 0, manualArc, 0)
        val candidateEffective = FloatArray(16)
        Matrix.multiplyMM(candidateEffective, 0, candidate, 0, buildRotationMatrix(base), 0)
        val vCurrent = ManualHorizon.centreDirection(currentEffective)
        val vPrime = ManualHorizon.centreDirection(candidateEffective)
        val lonCurrent = Math.atan2(vCurrent[2].toDouble(), vCurrent[0].toDouble()).toFloat()
        val lonPrime = Math.atan2(vPrime[2].toDouble(), vPrime[0].toDouble()).toFloat()
        return normalizeYaw(lonPrime - lonCurrent)
    }

    private fun arcballVector(x: Float, y: Float): FloatArray {
        val camera = plManager.camera as? PLCamera
        val fov = camera?.fov ?: PLConstants.kDefaultFov
        val f = (1.0 / Math.tan(Math.toRadians((fov / 2.0).toDouble()))).toFloat()

        val width = container.width.toFloat()
        val height = container.height.toFloat()

        val ndcX = (2f * x - width) / 4096f
        val ndcY = (height - 2f * y) / 4096f

        val dx = ndcX / f
        val dy = ndcY / f
        val dz = -1f
        val dLen = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val ax = -dx / dLen
        val ay = dy / dLen
        val az = -dz / dLen / 5.12f
        val aLen = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
        return floatArrayOf(ax / aLen, ay / aLen, az / aLen)
    }

    private fun arcballAxisAngle(from: FloatArray, to: FloatArray): FloatArray {
        val c = cross(from, to)
        val crossLen = kotlin.math.sqrt(c[0] * c[0] + c[1] * c[1] + c[2] * c[2])
        val dot = (from[0] * to[0] + from[1] * to[1] + from[2] * to[2]).coerceIn(-1f, 1f)

        if (crossLen < 1e-6f) {
            if (dot > 0f) {
                return floatArrayOf(1f, 0f, 0f, 0f)
            }
            val axis = normalize(cross(from, anyPerpendicular(from)))
            return floatArrayOf(axis[0], axis[1], axis[2], Math.PI.toFloat())
        }

        val axis = floatArrayOf(c[0] / crossLen, c[1] / crossLen, c[2] / crossLen)
        return floatArrayOf(axis[0], axis[1], axis[2], Math.acos(dot.toDouble()).toFloat())
    }

    private fun signedAngleAroundAxis(u0: FloatArray, u1: FloatArray, axis: FloatArray): Float {
        val p0 = projectToPlane(u0, axis)
        val p1 = projectToPlane(u1, axis)
        val l0 = kotlin.math.sqrt(p0[0] * p0[0] + p0[1] * p0[1] + p0[2] * p0[2])
        val l1 = kotlin.math.sqrt(p1[0] * p1[0] + p1[1] * p1[1] + p1[2] * p1[2])
        if (l0 < 1e-6f || l1 < 1e-6f) {
            return 0f
        }
        val a = floatArrayOf(p0[0] / l0, p0[1] / l0, p0[2] / l0)
        val b = floatArrayOf(p1[0] / l1, p1[1] / l1, p1[2] / l1)
        val dot = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f)
        val angle = Math.acos(dot.toDouble()).toFloat()
        val c = cross(a, b)
        val sign = c[0] * axis[0] + c[1] * axis[1] + c[2] * axis[2]
        return if (sign < 0f) -angle else angle
    }

    private fun poleAxis(): FloatArray? {
        val rcam = (plManager.camera as? PLCamera)?.getRotationMatrix() ?: return null
        return floatArrayOf(-rcam[4], -rcam[5], -rcam[6])
    }

    private fun projectToPlane(v: FloatArray, normal: FloatArray): FloatArray {
        val dot = v[0] * normal[0] + v[1] * normal[1] + v[2] * normal[2]
        return floatArrayOf(
            v[0] - dot * normal[0],
            v[1] - dot * normal[1],
            v[2] - dot * normal[2]
        )
    }

    private fun cross(a: FloatArray, b: FloatArray): FloatArray {
        return floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0]
        )
    }

    private fun normalize(v: FloatArray): FloatArray {
        val len = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (len < 1e-9f) {
            return floatArrayOf(0f, 0f, 0f)
        }
        return floatArrayOf(v[0] / len, v[1] / len, v[2] / len)
    }

    private fun anyPerpendicular(v: FloatArray): FloatArray {
        val absX = kotlin.math.abs(v[0])
        val absY = kotlin.math.abs(v[1])
        val absZ = kotlin.math.abs(v[2])
        val axis = if (absX < absY && absX < absZ) {
            floatArrayOf(1f, 0f, 0f)
        } else if (absY < absZ) {
            floatArrayOf(0f, 1f, 0f)
        } else {
            floatArrayOf(0f, 0f, 1f)
        }
        return normalize(cross(v, axis))
    }

    private fun resetManualArc() {
        Matrix.setIdentityM(manualArc, 0)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_ROTATION_VECTOR) {
            val tempMatrix = FloatArray(16)
            SensorManager.getRotationMatrixFromVector(tempMatrix, event.values)
            currentRotationMatrix = tempMatrix
            lastRotationVector = event.values.copyOf()

            if (!manualMode) {
                applySensorRotation(tempMatrix)
            } else {
                levelHorizon(event.values.copyOf())
            }
        }
    }

    /**
     * Folds the absolute roll correction for [rotationVector] into
     * [manualArc], so the direction from the centre of view toward
     * the panorama zenith points up on the screen, where "up" is
     * the projection of sky-up (the opposite of gravity) onto the
     * screen plane -- see [ManualHorizon.desiredUpAngle].  The
     * correction is absolute and directed (taken modulo 360°,
     * see [ManualHorizon.levelAlpha]): it is re-derived from the
     * current [manualArc] and the given sensor reading on every
     * call, rather than accumulated or tracked, so repeated
     * identical readings are a no-op once the view is level, and a
     * device flip that happens between sensor events is corrected
     * by the next reading.
     *
     * The correction is computed from `manualArc * buildRotationMatrix(base)`
     * -- i.e. from the state that is about to be rendered -- and
     * not from `PLCamera.getRotationMatrix()`, so it can be folded
     * into a pan *before* that pan is applied (see
     * [rotateManualArc]); reading the last-applied matrix would
     * correct the previous view, not the new one.  The view is
     * then applied exactly once, with the correction folded in:
     * a pan and its levelling must never be two separate
     * `setRotationMatrix` calls, or the GL thread can render the
     * un-levelled pan in between and the horizon visibly snaps
     * back on the next sensor event (wobble while dragging).
     *
     * Two singularities are handled here.  When the phone is flat
     * (screen normal within 10 degrees of vertical), the up
     * direction is ill-conditioned, so the last good up direction
     * is frozen and levelling continues against it.  When the
     * centre of view is within 20 degrees of a panorama pole,
     * the direction toward the zenith is ill-conditioned, so no
     * correction is folded in at all (arcball panning is left
     * as-is); levelling resumes as soon as the centre leaves
     * that region.  In both cases the current [manualArc] is
     * still applied.
     */
    private fun levelHorizon(rotationVector: FloatArray) {
        val base = manualBase ?: return
        val effective = FloatArray(16)
        Matrix.multiplyMM(effective, 0, manualArc, 0, buildRotationMatrix(base), 0)
        val zenith = ManualHorizon.zenithAngle(effective)
        val up = ManualHorizon.desiredUpAngleFromRotationVector(rotationVector)
        // Remember the last up direction seen when not flat, even
        // when levelling is disabled near a pole, so the first
        // correction after leaving the pole region uses a fresh
        // up direction.
        val effectiveUp = if (up != null) {
            lastGoodUpDeg = up
            up
        } else {
            lastGoodUpDeg
        }
        if (zenith != null && kotlin.math.abs(ManualHorizon.latitudeDeg(effective)) < POLE_DISABLE_LATITUDE_DEG) {
            val alpha = ManualHorizon.levelAlpha(zenith, effectiveUp)
            // The rendered matrix is Y180 * (manualArc * ...), so a
            // correction of alpha in the Y180 frame folds into manualArc
            // as RotZ(-alpha), since Y180 * RotZ(a) * Y180 = RotZ(-a).
            // Rotating about Z (the optical axis) leaves the centre
            // of view unchanged, so only the roll is projected out.
            manualArc = ManualHorizon.multiply(ManualHorizon.rotZ(-alpha), manualArc)
        }
        applySensorRotation(base)
    }

    /**
     * Rotates [manualArc] by [angleDeg] about [axis], with the
     * centre of view clamped to [MAX_LATITUDE_DEG] of the equator
     * (see [clampedDelta]).  The clamp keeps panning out of the
     * region where horizon levelling is disabled, so levelling
     * never has to snap back a large accumulated roll.
     */
    private fun rotateManualArc(axis: FloatArray, angleDeg: Float) {
        val base = manualBase ?: return
        val delta = FloatArray(16)
        Matrix.setRotateM(delta, 0, angleDeg, axis[0], axis[1], axis[2])
        val applied = if (latitudeWithinLimit(base, delta)) delta else clampedDelta(base, axis, angleDeg)
        val next = FloatArray(16)
        Matrix.multiplyMM(next, 0, applied, 0, manualArc, 0)
        manualArc = next
        // Level against the last sensor reading *before*
        // applying, not on the next sensor event: an arcball
        // delta about an arbitrary axis changes roll as well
        // as yaw/pitch, and applying it un-levelled lets the
        // GL thread render a tilted horizon until a sensor
        // event snaps it back.  The next sensor event
        // re-derives the (absolute) correction from scratch,
        // so a stale reading here is harmless; only when no
        // reading exists yet is the pan applied as-is.  This
        // also applies to a clamped delta: its yaw part is a
        // rotation about the panorama pole (which preserves
        // the zenith direction), and its scaled pitch part
        // changes the roll exactly as an unclamped pitch
        // would, so there is no roll component for levelling
        // to wrongly project away.
        val last = lastRotationVector
        if (last != null) levelHorizon(last) else applySensorRotation(base)
    }

    /** Whether applying [delta] keeps the centre of view within
     *  [MAX_LATITUDE_DEG], or moves it toward the equator (always
     *  allowed, even when starting beyond the limit). */
    private fun latitudeWithinLimit(base: FloatArray, delta: FloatArray): Boolean {
        val candidate = FloatArray(16)
        Matrix.multiplyMM(candidate, 0, delta, 0, manualArc, 0)
        val candidateEffective = FloatArray(16)
        Matrix.multiplyMM(candidateEffective, 0, candidate, 0, buildRotationMatrix(base), 0)
        val latitude = ManualHorizon.latitudeDeg(candidateEffective)
        if (kotlin.math.abs(latitude) <= MAX_LATITUDE_DEG) return true
        val currentEffective = FloatArray(16)
        Matrix.multiplyMM(currentEffective, 0, manualArc, 0, buildRotationMatrix(base), 0)
        return kotlin.math.abs(latitude) < kotlin.math.abs(ManualHorizon.latitudeDeg(currentEffective))
    }

    /**
     * The rotation [axis] / [angleDeg] with only its pitch part
     * (the component perpendicular to the panorama pole) reduced
     * to the largest fraction that keeps the centre of view
     * within [MAX_LATITUDE_DEG], its yaw part (the component
     * about the pole, see [poleAxisInDeltaFrame]) untouched.
     *
     * Decomposing in the pole frame, rather than projecting the
     * would-be centre onto the latitude limit along its
     * meridian and preserving a residual rotation about the
     * optical axis, is what makes the clamp behave like a
     * physical ball at a pole: longitude is singular at the
     * pole, so a centre target past the pole has a longitude
     * ~180 degrees away from the current one, and projecting
     * along that meridian either teleports the centre across
     * the pole or, for the small per-event deltas at the limit,
     * freezes the centre entirely while only a (wrong-axis)
     * optical-axis roll survives.  A rotation about the pole
     * instead preserves latitude exactly and moves the centre
     * in longitude, so a drag that would pitch past the pole
     * still orbits the pole.  Likewise, for a touch beyond the
     * pole the yaw and pitch components move the centre in
     * opposite longitudes; scaling only the pitch component
     * (and only when the full delta would exceed the limit)
     * leaves such drags that move the latitude toward the
     * equator to the unclamped path, instead of inverting
     * them to a yaw-only residual.
     */
    private fun clampedDelta(base: FloatArray, axis: FloatArray, angleDeg: Float): FloatArray {
        val pole = poleAxisInDeltaFrame() ?: return FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val yawAngle = (axis[0] * pole[0] + axis[1] * pole[1] + axis[2] * pole[2]) * angleDeg
        val pitch = floatArrayOf(
            axis[0] - (axis[0] * pole[0] + axis[1] * pole[1] + axis[2] * pole[2]) * pole[0],
            axis[1] - (axis[0] * pole[0] + axis[1] * pole[1] + axis[2] * pole[2]) * pole[1],
            axis[2] - (axis[0] * pole[0] + axis[1] * pole[1] + axis[2] * pole[2]) * pole[2]
        )
        val pitchLen = kotlin.math.sqrt(pitch[0] * pitch[0] + pitch[1] * pitch[1] + pitch[2] * pitch[2])
        if (pitchLen < 1e-6f) {
            // Pure yaw: latitude is already preserved.
            return FloatArray(16).also { Matrix.setRotateM(it, 0, yawAngle, pole[0], pole[1], pole[2]) }
        }
        val pitchAxis = floatArrayOf(pitch[0] / pitchLen, pitch[1] / pitchLen, pitch[2] / pitchLen)
        val pitchAngle = pitchLen * angleDeg

        fun deltaFor(fraction: Float): FloatArray {
            val qYaw = FloatArray(16)
            Matrix.setRotateM(qYaw, 0, yawAngle, pole[0], pole[1], pole[2])
            val qPitch = FloatArray(16)
            Matrix.setRotateM(qPitch, 0, pitchAngle * fraction, pitchAxis[0], pitchAxis[1], pitchAxis[2])
            val delta = FloatArray(16)
            Matrix.multiplyMM(delta, 0, qPitch, 0, qYaw, 0)
            return delta
        }

        // Largest pitch fraction that stays within the limit.
        // The yaw-only delta (fraction 0) always qualifies, as
        // a rotation about the pole preserves latitude.
        var lo = 0f
        var hi = 1f
        repeat(8) {
            val mid = (lo + hi) / 2f
            if (latitudeWithinLimit(base, deltaFor(mid))) lo = mid else hi = mid
        }
        return deltaFor(lo)
    }

    /** `m * v` for a 3-vector, ignoring the translation column. */
    private fun matVec3(m: FloatArray, v: FloatArray): FloatArray {
        val out = FloatArray(3)
        for (row in 0 until 3) {
            out[row] = m[row] * v[0] + m[4 + row] * v[1] + m[8 + row] * v[2]
        }
        return out
    }

    private fun applySensorRotation(baseMatrix: FloatArray) {
        val rotationMatrix = buildRotationMatrix(baseMatrix)
        val withArc = FloatArray(16)
        Matrix.multiplyMM(withArc, 0, manualArc, 0, rotationMatrix, 0)
        (plManager.camera as? PLCamera)?.setRotationMatrix(withArc)
    }

    private fun buildRotationMatrix(baseMatrix: FloatArray): FloatArray {
        val axesCorrection = FloatArray(16)
        Matrix.setRotateM(axesCorrection, 0, 180f, 0f, 1f, 0f)

        if (!isYawOffsetInitialized) {
            yawOffset = -deviceAzimuth(baseMatrix)
            isYawOffsetInitialized = true
        }

        val pitchRot = FloatArray(16)
        Matrix.setRotateM(pitchRot, 0, 90f, 1f, 0f, 0f)
        val yawRot = FloatArray(16)
        Matrix.setRotateM(yawRot, 0, 180f + yawOffset, 0f, 0f, 1f)
        val viewCorrection = FloatArray(16)
        Matrix.multiplyMM(viewCorrection, 0, yawRot, 0, pitchRot, 0)

        val intermediate = FloatArray(16)
        Matrix.multiplyMM(intermediate, 0, axesCorrection, 0, baseMatrix, 0)
        val rotationMatrix = FloatArray(16)
        Matrix.multiplyMM(rotationMatrix, 0, intermediate, 0, viewCorrection, 0)
        return rotationMatrix
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }
}
