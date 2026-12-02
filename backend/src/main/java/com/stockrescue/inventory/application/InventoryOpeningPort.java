package com.stockrescue.inventory.application;

import java.util.UUID;

import com.stockrescue.inventory.application.InventoryCommands.OpeningBalance;
import com.stockrescue.inventory.application.InventoryCommands.OpeningBalanceResult;

/** Narrow application boundary for posting an approved physical opening count to the inventory ledger. */
public interface InventoryOpeningPort {
    OpeningBalanceResult activateOpeningBalance(UUID actor, UUID organization, UUID store, OpeningBalance request);
}
