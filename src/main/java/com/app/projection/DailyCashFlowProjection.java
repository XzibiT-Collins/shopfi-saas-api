package com.app.projection;

import com.app.enums.EntryType;

import java.math.BigDecimal;
import java.time.LocalDate;

public interface DailyCashFlowProjection {
    LocalDate getDate();
    EntryType getEntryType();
    BigDecimal getTotal();
}
