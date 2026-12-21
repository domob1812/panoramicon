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
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package eu.domob.panoramicon

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Geometry for keeping the horizon level in manual mode: given the
 * currently rendered view and a rotation-vector sensor reading,
 * work out the roll correction that aligns the direction from the
 * centre of view toward the panorama zenith with the direction
 * that points up on the screen.  The up direction is determined
 * absolutely, on every call, by projecting sky-up (the opposite
 * of gravity) onto the screen plane -- no history, unwrapping, or
 * tracking of previous readings is involved, so a flip that
 * happens between sensor events is corrected from the next
 * reading alone (see [desiredUpAngle] and [levelAlpha]).
 *
 * All matrices are 4x4 in column-major layout (`m[col * 4 + row]`);
 * vectors are `FloatArray(3)`.  This object has no Android
 * dependencies.
 */
object ManualHorizon {

    /** Panorama pole in local sphere coordinates (top of the equirect). */
    private val PANORAMA_POLE = floatArrayOf(0f, 1f, 0f)

    /** Below this, the component of the pole perpendicular to the centre is degenerate (looking at a pole). */
    private const val EPS_POLE = 1e-6f

    /**
     * Below this, the projection of sky-up onto the screen plane is
     * too small to trust: the screen normal is within 10 degrees of
     * vertical (the phone is flat, pointing almost straight up or
     * down), where the in-screen up direction is ill-conditioned.
     * `sin(10 degrees)`.  Callers freeze the last good up direction
     * in that case and keep levelling against it.
     */
    private const val FLAT_PROJECTION_EPS = 0.17364818f

    // -- sensor side: absolute up direction ------------------------------

    /**
     * Sky-up expressed in device coordinates, from a
     * `TYPE_ROTATION_VECTOR` reading ([values] of length 3 or 4).
     *
     * Android's world frame has Z pointing to the sky (X = East,
     * Y = magnetic north), so up is `(0, 0, 1)` in world coordinates.
     * The rotation-vector quaternion maps device to world
     * (`v_world = q * v_device * q^-1`), so expressing a world vector
     * in device coordinates uses the conjugate quaternion.
     */
    fun worldUpFromRotationVector(values: FloatArray): FloatArray? {
        if (values.size < 3) return null
        val x = values[0]
        val y = values[1]
        val z = values[2]
        val w = if (values.size >= 4) values[3]
        else sqrt(max(0f, 1f - x * x - y * y - z * z))
        val len = sqrt(x * x + y * y + z * z + w * w)
        if (len < 1e-9f) return null
        val q = floatArrayOf(-x / len, -y / len, -z / len, w / len)
        return rotateByQuaternion(floatArrayOf(0f, 0f, 1f), q)
    }

    /**
     * Absolute angle (degrees, in `(-180, 180]`) of the direction
     * that points up on the screen, from sky-up [uD] in device
     * coordinates (device x = right, y = up the screen).
     *
     * This is simply the direction of the projection of sky-up
     * onto the screen plane, `(uD[0], uD[1])` -- equivalently, the
     * negative of the projection of gravity, i.e. the in-screen
     * gradient direction of the gravitational potential.  It is a
     * directed angle, not a line angle: it distinguishes up from
     * down, and it is deliberately *not* canonicalised to
     * `(-90, 90]`.  Canonicalising a horizon *line* to that range
     * (and flipping the vector when its x-component is negative)
     * throws away exactly the up/down information that levelling
     * needs, and makes the derived "up" jump by 180 degrees when
     * the device rolls past 90 degrees.  Returns `null` when the
     * projection is too small to be meaningful (see
     * [FLAT_PROJECTION_EPS]).
     */
    fun desiredUpAngle(uD: FloatArray): Float? {
        if (sqrt(uD[0] * uD[0] + uD[1] * uD[1]) < FLAT_PROJECTION_EPS) return null
        return Math.toDegrees(atan2(uD[1].toDouble(), uD[0].toDouble())).toFloat()
    }

    fun desiredUpAngleFromRotationVector(values: FloatArray): Float? {
        val uD = worldUpFromRotationVector(values) ?: return null
        return desiredUpAngle(uD)
    }

    // -- view side: direction toward the zenith -------------------------

    /**
     * Angle (degrees, in `(-180, 180]`) of the direction from the
     * centre of view toward the panorama zenith, measured in camera
     * space.  Returns `null` when the centre is (nearly) at a
     * panorama pole, where no such direction exists.
     *
     * [levelAlpha] compares this directly (modulo 360°) with the
     * absolute up direction from [desiredUpAngle].  The renderer
     * applies a fixed 180° rotation about Y before the camera
     * matrix, so the matrix actually applied to panorama
     * points is `Y180 * effective`; the direction is computed in
     * that frame, with the centre direction taken from the optical
     * axis `(0, 0, -1)` and the zenith direction from the component
     * of [PANORAMA_POLE] perpendicular to it.
     */
    fun zenithAngle(effective: FloatArray): Float? {
        val frame = multiply(rotY180(), effective)
        val vP = matTransposeVec(frame, floatArrayOf(0f, 0f, -1f))
        val dot = PANORAMA_POLE[0] * vP[0] + PANORAMA_POLE[1] * vP[1] + PANORAMA_POLE[2] * vP[2]
        val nP = floatArrayOf(
            PANORAMA_POLE[0] - dot * vP[0],
            PANORAMA_POLE[1] - dot * vP[1],
            PANORAMA_POLE[2] - dot * vP[2]
        )
        if (length(nP) < EPS_POLE) return null
        val nC = matVec(frame, normalize(nP))
        return Math.toDegrees(atan2(nC[1].toDouble(), nC[0].toDouble())).toFloat()
    }

    /**
     * Centre of view as a unit vector in panorama (local sphere)
     * coordinates, where the panorama pole is `(0, 1, 0)`.  See
     * [zenithAngle] for the frame convention.
     */
    fun centreDirection(effective: FloatArray): FloatArray {
        val frame = multiply(rotY180(), effective)
        return matTransposeVec(frame, floatArrayOf(0f, 0f, -1f))
    }

    /**
     * Latitude (degrees) of the centre of view: +90 at the panorama
     * zenith, -90 at the nadir, 0 on the equator.
     */
    fun latitudeDeg(effective: FloatArray): Float {
        val vP = centreDirection(effective)
        return Math.toDegrees(Math.asin(vP[1].coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    /**
     * Absolute roll correction (degrees, in `(-180, 180]`) that
     * turns the zenith direction [zenithDeg] onto the up direction
     * [upDeg].  Taken modulo 2pi, not pi: a view with the zenith
     * pointing down is *not* level, and a correction of ~180
     * degrees is applied to flip it back up.
     *
     * This is absolute rather than incremental: it is derived
     * solely from the current [zenithDeg] and the current
     * [upDeg], with no memory of earlier readings.  A gradual roll
     * therefore yields small corrections, while a flip of the
     * device that happens entirely between two sensor events
     * (e.g. turning it over around the long device axis, so that
     * the up projection reverses) is still caught by the next
     * reading, which reports the reversed up direction and
     * produces the corresponding large correction.  Because the
     * result is recomputed from the current view, applying it
     * repeatedly with the same sensor reading is a no-op once the
     * view is level, and a single stray reading cannot leave the
     * view permanently upside down -- the next valid reading
     * re-derives the correction from scratch.  The `+180` / `-180`
     * branch cut is not a discontinuity in the result, since a
     * rotation by +180 degrees and by -180 degrees are the same
     * rotation.  The only remaining ambiguity would be at a
     * panorama pole, where the direction to the zenith is
     * undefined; the caller disables levelling within 20 degrees
     * of a pole, so [zenithDeg] stays well defined whenever a
     * correction is applied.
     */
    fun levelAlpha(zenithDeg: Float, upDeg: Float): Float {
        var alpha = upDeg - zenithDeg
        if (alpha > 180f) alpha -= 360f
        if (alpha <= -180f) alpha += 360f
        return alpha
    }

    // -- matrix / vector helpers (column-major) --------------------------

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        require(a.size == 16 && b.size == 16)
        val out = FloatArray(16)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += a[k * 4 + row] * b[col * 4 + k]
                }
                out[col * 4 + row] = sum
            }
        }
        return out
    }

    /** Rotation about the +Z axis by [angleDeg] degrees, column-major. */
    fun rotZ(angleDeg: Float): FloatArray {
        val a = Math.toRadians(angleDeg.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        return FloatArray(16).also {
            it[0] = c; it[1] = s
            it[4] = -s; it[5] = c
            it[10] = 1f; it[15] = 1f
        }
    }

    private fun rotY180(): FloatArray = FloatArray(16).also {
        it[0] = -1f; it[5] = 1f; it[10] = -1f; it[15] = 1f
    }

    /** `m * v` for a 3-vector (ignores the translation column). */
    private fun matVec(m: FloatArray, v: FloatArray): FloatArray {
        val out = FloatArray(3)
        for (row in 0 until 3) {
            var sum = 0f
            for (col in 0 until 3) {
                sum += m[col * 4 + row] * v[col]
            }
            out[row] = sum
        }
        return out
    }

    /** `m^T * v` for a 3-vector. */
    private fun matTransposeVec(m: FloatArray, v: FloatArray): FloatArray {
        val out = FloatArray(3)
        for (row in 0 until 3) {
            var sum = 0f
            for (col in 0 until 3) {
                sum += m[row * 4 + col] * v[col]
            }
            out[row] = sum
        }
        return out
    }

    private fun length(v: FloatArray): Float =
        sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun normalize(v: FloatArray): FloatArray {
        val len = length(v)
        return if (len < 1e-9f) floatArrayOf(0f, 0f, 0f)
        else floatArrayOf(v[0] / len, v[1] / len, v[2] / len)
    }

    /** Rotate [v] by unit quaternion [q] = (x, y, z, w): `q * (v, 0) * q^-1`. */
    private fun rotateByQuaternion(v: FloatArray, q: FloatArray): FloatArray {
        val (qx, qy, qz, qw) = q
        val tx = 2f * (qy * v[2] - qz * v[1])
        val ty = 2f * (qz * v[0] - qx * v[2])
        val tz = 2f * (qx * v[1] - qy * v[0])
        return floatArrayOf(
            v[0] + qw * tx + qy * tz - qz * ty,
            v[1] + qw * ty + qz * tx - qx * tz,
            v[2] + qw * tz + qx * ty - qy * tx
        )
    }
}
