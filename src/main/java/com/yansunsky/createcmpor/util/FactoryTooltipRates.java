package com.yansunsky.createcmpor.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 只用于工厂提示的每秒速率。 */
public final class FactoryTooltipRates {
    private FactoryTooltipRates() {
    }

    public static String format(double perSecond) {
        return Double.isFinite(perSecond)
                ? BigDecimal.valueOf(perSecond).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                : Double.toString(perSecond);
    }

    public static double average(int[] samples) {
        if (samples.length == 0) {
            return 0;
        }
        long total = 0;
        for (int value : samples) {
            total += value;
        }
        return total / (double) samples.length;
    }
}
