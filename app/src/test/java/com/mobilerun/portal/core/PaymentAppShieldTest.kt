package com.mobilerun.portal.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentAppShieldTest {

    @Test
    fun detectsMajorIndianUpiAndBankingApps() {
        assertTrue(PaymentAppShield.isProtectedApp("com.phonepe.app"))
        assertTrue(PaymentAppShield.isProtectedApp("com.google.android.apps.nbu.paisa.user"))
        assertTrue(PaymentAppShield.isProtectedApp("net.one97.paytm"))
        assertTrue(PaymentAppShield.isProtectedApp("in.org.npci.upiapp"))
        assertTrue(PaymentAppShield.isProtectedApp("com.dreamplug.androidapp"))
        assertTrue(PaymentAppShield.isProtectedApp("com.sbi.lotusintouch"))
        assertTrue(PaymentAppShield.isProtectedApp("com.snapwork.hdfc"))
        assertTrue(PaymentAppShield.isProtectedApp("com.csam.icici.bank.imobile"))
    }

    @Test
    fun detectsSensitivePaymentActivitiesInsideOtherApps() {
        assertTrue(PaymentAppShield.isProtectedApp("com.whatsapp", "com.whatsapp.payments.ui.IndiaUpiPaymentActivity"))
        assertTrue(PaymentAppShield.isProtectedApp("in.amazon.mShop.android.shopping", "com.amazon.mShop.checkout.PayActivity"))
        assertTrue(PaymentAppShield.isProtectedApp("com.example.shop", "com.npci.clactivity.PinEntry"))
    }

    @Test
    fun allowsNormalEverydayApps() {
        assertFalse(PaymentAppShield.isProtectedApp("com.google.android.youtube", "com.google.android.apps.youtube.app.watchwhile.WatchWhileActivity"))
        assertFalse(PaymentAppShield.isProtectedApp("com.whatsapp", "com.whatsapp.Conversation"))
        assertFalse(PaymentAppShield.isProtectedApp("in.swiggy.android", "in.swiggy.android.activities.HomeActivity"))
    }
}
