package com.vaultflow.shared

import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.connectors.UpiNotificationParser
import com.vaultflow.shared.connectors.UpiParseResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Slice 10 golden cases for the UPI / bank notification parser. ALL texts are synthetic (made-up
 * names, VPAs, account digits and amounts in the shapes the apps use); no real notification was copied.
 */
class UpiParserTest {
    private data class Case(val pkg: String, val title: String?, val text: String?, val expected: UpiParseResult)

    private val gpay = "com.google.android.apps.nbu.paisa.user"
    private val phonepe = "com.phonepe.app"
    private val paytm = "net.one97.paytm"
    private val sms = "com.google.android.apps.messaging"
    private val bhim = "in.org.npci.upiapp"

    private fun tx(paise: Long, dir: String, cp: String, app: String) = UpiParseResult.Transaction(paise, dir, cp, app)
    private val drop = UpiParseResult.DroppedSensitive
    private val none = UpiParseResult.NotTransaction

    private val cases = listOf(
        // --- GPay ---
        Case(gpay, "₹500 paid to Asha Verma", "Paid via UPI", tx(50_000, "debit", "Asha Verma", "gpay")),
        Case(gpay, "Payment successful", "You paid ₹1,250 to Tiffin Corner", tx(125_000, "debit", "Tiffin Corner", "gpay")),
        Case(gpay, "Ravi Menon paid you ₹200", "Tap to view", tx(20_000, "credit", "Ravi Menon", "gpay")),
        Case(gpay, null, "Paid ₹75.50 to chaiwala.demo@okaxis", tx(7_550, "debit", "chaiwala.demo@okaxis", "gpay")),
        Case(gpay, "₹999 received from Demo Traders", null, tx(99_900, "credit", "Demo Traders", "gpay")),
        // --- PhonePe ---
        Case(phonepe, "Paid ₹349 to Sample Foods", "Transaction ID T2612250001", tx(34_900, "debit", "Sample Foods", "phonepe")),
        Case(phonepe, "Received ₹1,000 from Anil Demo", null, tx(100_000, "credit", "Anil Demo", "phonepe")),
        Case(phonepe, "₹2,000 sent to Meera Test", "Money sent successfully", tx(200_000, "debit", "Meera Test", "phonepe")),
        Case(phonepe, "Refund of ₹120 received", "from Demo Mart", tx(12_000, "credit", "Demo Mart", "phonepe")),
        // --- Paytm ---
        Case(paytm, "Rs.150 paid to Ride Demo India Successfully", null, tx(15_000, "debit", "Ride Demo India", "paytm")),
        Case(paytm, "Received Rs 500 from Kiran Sample", "in your Paytm UPI", tx(50_000, "credit", "Kiran Sample", "paytm")),
        Case(paytm, "Paid Rs.99 to Stream Demo", null, tx(9_900, "debit", "Stream Demo", "paytm")),
        // --- BHIM ---
        Case(bhim, "Transaction successful", "₹60 sent to sabzi.test@upi", tx(6_000, "debit", "sabzi.test@upi", "bhim")),
        // --- Bank SMS shown by the messaging app ---
        Case(sms, "AX-DEMOBK", "Rs.2,500.00 debited from A/c XX1234 on 25-12-26 to VPA food.demo@icici (UPI Ref No 600000000001).", tx(250_000, "debit", "food.demo@icici", "sms")),
        Case(sms, "VM-TESTBK", "INR 1,000.00 credited to A/c XX9876 by VPA anil.demo@ybl UPI Ref 600000000002", tx(100_000, "credit", "anil.demo@ybl", "sms")),
        Case(sms, "JD-SAMPLE", "Your a/c no. XXXXXXXX1234 is debited for Rs.300.00 on 25-12-2026 and credited to a/c no. XXXXXXXX5678 (UPI Ref no 600000000003)", tx(30_000, "debit", "", "sms")),
        Case(sms, "BZ-DEMOBK", "Sent Rs.120.00 From Demo Bank A/C x1234 To Raju Tea Stall On 25/12/26 Ref 600000000004", tx(12_000, "debit", "Raju Tea Stall", "sms")),
        Case(sms, "SB-DEMO", "Dear UPI user A/C X1234 debited by 450.0 on date 25Dec26 trf to Demo Kirana Refno 600000000005", tx(45_000, "debit", "Demo Kirana", "sms")),
        Case(sms, "IC-DEMO", "Demo Bank Acct XX123 debited for Rs 230.00 on 25-Dec-26; Quick Demo credited. UPI:600000000006", tx(23_000, "debit", "Quick Demo", "sms")),
        Case(sms, "HD-DEMO", "Rs 500 spent on Demo Card xx1234 at SHOPDEMO on 2026-12-25. Avl Limit: Rs 50,000", tx(50_000, "debit", "SHOPDEMO", "sms")),
        Case(sms, "AX-DEMO", "Rs 10,000.00 credited to your account from Salary Demo Pvt Ltd on 25-12-26", tx(1_000_000, "credit", "Salary Demo Pvt Ltd", "sms")),
        Case(sms, "KT-DEMO", "Paid Rs 40 to 9876543210@ybl via UPI", tx(4_000, "debit", "#@ybl", "sms")),
        // --- OTP / PIN / password: dropped BEFORE anything is extracted ---
        Case(sms, "AD-DEMO", "123456 is your OTP for a transaction of Rs 5,000 at SHOPDEMO. Do not share.", drop),
        Case(sms, "AD-DEMO", "Your one time password is 4321 for Demo Bank login", drop),
        Case(sms, "AD-DEMO", "Use OTP 998877 to verify your payment of ₹1,999", drop),
        Case(gpay, "Enter UPI PIN", "to pay ₹500 to Demo Store", drop),
        Case(phonepe, "Never share your UPI PIN", "PhonePe will never ask for it", drop),
        Case(sms, "AD-DEMO", "Your verification code is 5521. Valid for 10 minutes.", drop),
        Case(sms, "AD-DEMO", "Do not share your CVV or password with anyone. Rs 100 debited.", drop),
        Case(paytm, "Login code", "Your code is 778899", drop),
        Case(sms, "AD-DEMO", "Your MPIN was changed successfully", drop),
        // --- not a completed transaction ---
        Case(gpay, "Get ₹100 cashback", "on your next recharge", none),
        Case(phonepe, "Payment request", "Ravi Demo has requested ₹300", none),
        Case(paytm, "Payment failed", "₹200 to Demo Store could not be completed", none),
        Case(sms, "AD-DEMO", "Your electricity bill of Rs 1,200 is due on 28-12-2026", none),
        Case(sms, "AD-DEMO", "Rs 499 will be debited on 01-01-2027 for your Demo subscription (auto-pay)", none),
        Case(gpay, "Hi there", "Check out what's new in the app", none),
        // --- package not on the payments allowlist: not parsed at all ---
        Case("com.example.chat", "Asha", "Paid ₹500 to you for lunch", UpiParseResult.IgnoredPackage),
    )

    @Test
    fun goldenCases() {
        val failures = mutableListOf<String>()
        cases.forEachIndexed { i, c ->
            val got = UpiNotificationParser.parse(RawNotification(c.pkg, c.title, c.text, 1_798_000_000_000L + i, "k$i"))
            if (got != c.expected) failures += "#$i expected=${c.expected} got=$got"
        }
        assertEquals(emptyList(), failures)
        assertTrue(cases.size >= 30, "need ≥30 golden cases, have ${cases.size}")
        assertTrue(cases.count { it.expected == drop } >= 8)
    }

    @Test
    fun paiseArithmeticIsExact() {
        assertEquals(125_050L, UpiNotificationParser.toPaise("1,250.5"))
        assertEquals(1L, UpiNotificationParser.toPaise("0.01"))
        assertEquals(1_000_000_000L, UpiNotificationParser.toPaise("10000000"))
        assertEquals(null, UpiNotificationParser.toPaise("1.2.3"))
        assertEquals(null, UpiNotificationParser.toPaise("99999999999"))
    }
}
