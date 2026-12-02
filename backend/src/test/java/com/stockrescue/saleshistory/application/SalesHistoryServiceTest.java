package com.stockrescue.saleshistory.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.stockrescue.access.application.AccessPolicy;
import com.stockrescue.platform.audit.AuditWriter;
import com.stockrescue.saleshistory.domain.HistoricalBusinessDatePolicy;
import com.stockrescue.saleshistory.domain.ObservationKind;
import com.stockrescue.saleshistory.domain.SalesHistoryFailure;
import com.stockrescue.saleshistory.persistence.SalesHistoryRepository;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SalesHistoryServiceTest {
    private static final UUID ORGANIZATION = UUID.randomUUID();
    private static final UUID RUN = UUID.randomUUID();
    private static final UUID STORE = UUID.randomUUID();
    private static final UUID PRODUCT = UUID.randomUUID();
    private static final UUID SOURCE = UUID.randomUUID();
    private static final UUID SOURCE_IDENTITY = UUID.randomUUID();
    private static final UUID FILE = UUID.randomUUID();

    @Test
    void rejectsCurrentAndFutureLocalDatesBeforeWritingAnObservation() {
        Instant now = Instant.parse("2026-03-29T00:30:00Z");
        var repository = repository("America/Los_Angeles");
        var service = service(repository, now);

        assertThatThrownBy(() -> activate(service, LocalDate.parse("2026-03-28"), "America/Los_Angeles"))
                .isInstanceOf(SalesHistoryFailure.class)
                .extracting(failure -> ((SalesHistoryFailure) failure).kind())
                .isEqualTo(SalesHistoryFailure.Kind.DATE_NOT_CLOSED);
        assertThatThrownBy(() -> activate(service, LocalDate.parse("2026-03-29"), "America/Los_Angeles"))
                .isInstanceOf(SalesHistoryFailure.class);
        assertThatThrownBy(() -> activate(service, LocalDate.parse("2026-03-28"), "America/Los_Angeles",
                ObservationKind.AVAILABILITY))
                .isInstanceOf(SalesHistoryFailure.class);
        assertThatThrownBy(() -> activate(service, LocalDate.parse("2026-03-29"), "America/Los_Angeles",
                ObservationKind.AVAILABILITY))
                .isInstanceOf(SalesHistoryFailure.class);

        verify(repository, times(4)).lockActiveReferences(ORGANIZATION, STORE, PRODUCT);
        verify(repository, never()).byBusinessIdentity(ORGANIZATION, ObservationKind.DAILY_SALES, STORE, PRODUCT,
                LocalDate.parse("2026-03-28"), false);
        verify(repository, never()).byBusinessIdentity(ORGANIZATION, ObservationKind.DAILY_SALES, STORE, PRODUCT,
                LocalDate.parse("2026-03-29"), false);
        verify(repository, never()).byBusinessIdentity(ORGANIZATION, ObservationKind.AVAILABILITY, STORE, PRODUCT,
                LocalDate.parse("2026-03-28"), false);
        verify(repository, never()).byBusinessIdentity(ORGANIZATION, ObservationKind.AVAILABILITY, STORE, PRODUCT,
                LocalDate.parse("2026-03-29"), false);
        verify(repository, never()).insertObservation(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void acceptsPreviousStoreLocalDateAcrossTimeZonesAndDaylightSavingTransition() {
        Instant nearWarsawMidnight = Instant.parse("2026-03-29T00:30:00Z");
        var warsaw = repository("Europe/Warsaw");
        when(warsaw.byBusinessIdentity(ORGANIZATION, ObservationKind.DAILY_SALES, STORE, PRODUCT,
                LocalDate.parse("2026-03-28"), false)).thenReturn(Optional.empty());
        var result = activate(service(warsaw, nearWarsawMidnight), LocalDate.parse("2026-03-28"), "Europe/Warsaw");
        assertThat(result.created()).isTrue();
        verify(warsaw).insertObservation(ORGANIZATION, result.observationId(), ObservationKind.DAILY_SALES,
                STORE, PRODUCT, LocalDate.parse("2026-03-28"), "Europe/Warsaw", SOURCE, SOURCE_IDENTITY, RUN);

        Instant beforeUsClockJump = Instant.parse("2026-03-08T09:59:00Z");
        Instant afterUsClockJump = Instant.parse("2026-03-08T10:01:00Z");
        assertThat(LocalDate.ofInstant(beforeUsClockJump, ZoneId.of("America/Los_Angeles")))
                .isEqualTo(LocalDate.parse("2026-03-08"));
        assertThat(LocalDate.ofInstant(afterUsClockJump, ZoneId.of("America/Los_Angeles")))
                .isEqualTo(LocalDate.parse("2026-03-08"));
        assertThat(HistoricalBusinessDatePolicy.isClosed(LocalDate.parse("2026-03-08"),
                "America/Los_Angeles", beforeUsClockJump)).isFalse();
        assertThat(HistoricalBusinessDatePolicy.isClosed(LocalDate.parse("2026-03-07"),
                "America/Los_Angeles", beforeUsClockJump)).isTrue();
        assertThat(HistoricalBusinessDatePolicy.isClosed(LocalDate.parse("2026-03-08"),
                "America/Los_Angeles", afterUsClockJump)).isFalse();
        assertThat(HistoricalBusinessDatePolicy.isClosed(LocalDate.parse("2026-03-07"),
                "America/Los_Angeles", afterUsClockJump)).isTrue();
    }

    @Test
    void rejectsExtremeHistoryQueryRangeBeforeRepositoryAccess() {
        var repository = mock(SalesHistoryRepository.class);
        var service = service(repository, Instant.parse("2026-03-29T00:30:00Z"));

        assertThatThrownBy(() -> service.query(UUID.randomUUID(), ORGANIZATION, ObservationKind.DAILY_SALES,
                STORE, LocalDate.MIN, LocalDate.MAX, null, null, null, 10))
                .isInstanceOf(SalesHistoryFailure.class)
                .extracting(failure -> ((SalesHistoryFailure) failure).kind())
                .isEqualTo(SalesHistoryFailure.Kind.INVALID_INPUT);
    }

    private static SalesHistoryRepository repository(String timezone) {
        var repository = mock(SalesHistoryRepository.class);
        when(repository.lockActiveReferences(ORGANIZATION, STORE, PRODUCT))
                .thenReturn(new SalesHistoryRepository.ReferenceState(timezone, true, 4, true, 8));
        return repository;
    }

    private static SalesHistoryService service(SalesHistoryRepository repository, Instant now) {
        return new SalesHistoryService(mock(AccessPolicy.class), repository, mock(AuditWriter.class),
                Clock.fixed(now, ZoneOffset.UTC));
    }

    private static SalesHistoryService.ImportedResult activate(SalesHistoryService service, LocalDate date, String timezone) {
        return activate(service, date, timezone, ObservationKind.DAILY_SALES);
    }

    private static SalesHistoryService.ImportedResult activate(SalesHistoryService service, LocalDate date, String timezone,
            ObservationKind kind) {
        return service.activateImported(ORGANIZATION, RUN, 1, 1, FILE, SOURCE, SOURCE_IDENTITY, 1,
                kind, STORE, PRODUCT, date, timezone, 4, 8, kind == ObservationKind.DAILY_SALES ? 0L : null,
                kind == ObservationKind.AVAILABILITY ? false : null, "daily-report");
    }
}
