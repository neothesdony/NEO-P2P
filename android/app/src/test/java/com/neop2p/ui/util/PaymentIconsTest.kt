package com.neop2p.ui.util

import com.neop2p.R
import org.junit.Assert.assertEquals
import org.junit.Test

class PaymentIconsTest {
    @Test
    fun bankMethodsGetBankIcon() {
        assertEquals(R.drawable.ic_account_balance, fiatMethodIcon("bca"))
        assertEquals(R.drawable.ic_account_balance, fiatMethodIcon("mandiri"))
        assertEquals(R.drawable.ic_account_balance, fiatMethodIcon("seabank"))
    }

    @Test
    fun ewalletMethodsGetWalletIcon() {
        assertEquals(R.drawable.ic_account_balance_wallet, fiatMethodIcon("gopay"))
        assertEquals(R.drawable.ic_account_balance_wallet, fiatMethodIcon("ovo"))
        assertEquals(R.drawable.ic_account_balance_wallet, fiatMethodIcon("shopeepay"))
    }

    @Test
    fun unknownOrNullGetsBankDefault() {
        assertEquals(R.drawable.ic_account_balance, fiatMethodIcon("nonexistent_rail"))
        assertEquals(R.drawable.ic_account_balance, fiatMethodIcon(null))
    }
}