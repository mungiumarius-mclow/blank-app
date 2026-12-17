package com.psadiag.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Decoding checked against the scaling published in PSA-RE for EDC17C60. */
class PSARealDIDsTest {

    private fun decode(did: String, vararg bytes: Int): Double =
        PSARealDIDs.findDID(did)!!.decode(bytes.toList())

    @Test
    fun engineSpeed_isPlainRpm() = assertEquals(791.0, decode("D400", 0x03, 0x17), 1e-9)

    @Test
    fun vehicleSpeed_is128thKmh() = assertEquals(50.0, decode("D402", 0x19, 0x00), 1e-9)

    @Test
    fun coolant_isTenthKelvin() = assertEquals(89.96, decode("D415", 0x0E, 0x2F), 1e-6)

    @Test
    fun coolant_belowZero() = assertEquals(-10.04, decode("D415", 0x0A, 0x47), 1e-6)

    @Test
    fun oilTemperature_offsetMinus50() = assertEquals(90.0, decode("D47D", 0x08, 0xC0), 1e-9)

    @Test
    fun boost_isSignedMillibar() {
        assertEquals(1.25, decode("D47E", 0x04, 0xE2), 1e-9)
        assertEquals(-0.001, decode("D47E", 0xFF, 0xFF), 1e-9)
    }

    @Test
    fun railPressure_isTenthBar() = assertEquals(350.0, decode("D446", 0x0D, 0xAC), 1e-9)

    @Test
    fun battery_is128thVolt() = assertEquals(14.0, decode("D78A", 0x07, 0x00), 1e-9)

    @Test
    fun sootLoad_is1024thGramPerLitre() = assertEquals(2.0, decode("D54A", 0x08, 0x00), 1e-9)

    @Test
    fun sootMass_is128thGram() = assertEquals(10.0, decode("D526", 0x05, 0x00), 1e-9)

    @Test
    fun distanceSinceRegen_is16thKm() = assertEquals(250.0, decode("D519", 0x0F, 0xA0), 1e-9)

    @Test
    fun injectorCorrection_unityAt8000h() = assertEquals(1.0, decode("D546", 0x80, 0x00), 1e-9)

    @Test
    fun shortAnswer_isNotAValue() = assertTrue(decode("D400", 0x03).isNaN())

    @Test
    fun everyDidTheAppReads_hasADefinition() {
        val used = with(PSAProtocol.DIDs) {
            listOf(
                ENGINE_RPM, VEHICLE_SPEED, COOLANT_TEMP, FUEL_RAIL_PRESSURE, ACCELERATOR_PEDAL, OIL_TEMP,
                BOOST_PRESSURE, INTAKE_AIR_TEMP, ENGINE_TORQUE, BATTERY_VOLTAGE, DPF_KM_SINCE_REGEN,
                DPF_DIFFERENTIAL_PRESSURE, DPF_REGEN_STATUS, DPF_AVG_KM_BETWEEN_REGENS, DPF_SOOT_MASS,
                EXHAUST_TEMP_UPSTREAM, DPF_ASH_CLOGGING, DPF_SOOT_LOADING, EXHAUST_TEMP_DOWNSTREAM,
                ADDITIVE_QUANTITY
            ) + INJECTOR_CORRECTIONS
        }
        used.forEach { assertNotNull(it, PSARealDIDs.findDID(it)) }
        assertEquals(used.size, used.toSet().size)
    }
}
