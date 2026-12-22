package com.neop2p.ui.util

import androidx.annotation.DrawableRes
import com.neop2p.FiatCategory
import com.neop2p.FiatMethod
import com.neop2p.R

/**
 * Category icon for a fiat-method id. There are no licensed per-provider brand
 * assets, so the scannable signal is the CATEGORY: bank transfer vs e-wallet.
 * Unknown / legacy ids (not in [FiatMethod]) fall back to the bank icon — the
 * conservative default — so a stale offer row can never crash the chip.
 */
@DrawableRes
fun fiatMethodIcon(methodId: String?): Int {
    val category = methodId?.let { FiatMethod.fromId(it) }?.category
    return when (category) {
        FiatCategory.DIGITAL_MONEY -> R.drawable.ic_account_balance_wallet
        FiatCategory.BANK_TRANSFER, null -> R.drawable.ic_account_balance
    }
}