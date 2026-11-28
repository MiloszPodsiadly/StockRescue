package com.stockrescue.access.application;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.stockrescue.access.application.EffectivePermissions.OrganizationAction;
import com.stockrescue.access.application.EffectivePermissions.StoreAction;
import com.stockrescue.access.application.EffectivePermissions.StorePermission;
import com.stockrescue.access.application.EffectivePermissions.StoreRole;
import com.stockrescue.access.application.OrganizationAccess.OrganizationRole;
import com.stockrescue.access.persistence.AccessRepository;
import org.springframework.stereotype.Service;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class AccessPolicy {
    private final AccessRepository access;

    public AccessPolicy(AccessRepository access) { this.access = access; }

    public List<OrganizationAccess> organizations(UUID actor, int offset, int limit) {
        if (offset < 0 || offset > 10000 || limit < 1 || limit > 101) throw new IllegalArgumentException();
        return access.organizations(actor, offset, limit);
    }

    public OrganizationAccess organization(UUID actor, UUID organization) {
        return access.organization(actor, organization).orElseThrow(OrganizationUnavailableException::new);
    }

    public EffectivePermissions permissions(UUID actor, UUID organization) {
        var rows = access.permissions(actor, organization);
        if (rows.isEmpty()) throw new OrganizationUnavailableException();
        var membership = rows.getFirst().organization();
        boolean admin = membership.role() == OrganizationRole.ORG_ADMIN;
        var grants = rows.stream().filter(row -> row.storeId() != null)
                .map(row -> new StorePermission(row.storeId(), row.role(), storeActions(row.role()))).toList();
        return new EffectivePermissions(membership,
                organizationActions(membership.role()),
                admin ? Arrays.asList(StoreAction.values()) : List.of(), grants);
    }

    public List<StoreAction> currentStoreActions(UUID actor, UUID organization, UUID store) {
        var permissions = permissions(actor, organization);
        if (!access.store(organization, store, false)) return List.of();
        try {
            return storeActions(permissions, store, true);
        } catch (OrganizationUnavailableException unavailable) {
            return List.of();
        }
    }

    public OrganizationAccess requireAdmin(UUID actor, UUID organization, boolean write) {
        var membership = write ? lock(actor, organization, true) : organization(actor, organization);
        if (membership.role() != OrganizationRole.ORG_ADMIN) throw new AccessDeniedException("Action unavailable");
        return membership;
    }

    public OrganizationAccess requireOrganizationAction(UUID actor, UUID organization, OrganizationAction action, boolean write) {
        boolean securityChange=action==OrganizationAction.MANAGE_FOOD_SAFETY_POLICY;
        var membership = write ? lock(actor, organization, securityChange) : organization(actor, organization);
        if (!organizationActions(membership.role()).contains(action)) throw new AccessDeniedException("Action unavailable");
        return membership;
    }

    private List<OrganizationAction> organizationActions(OrganizationRole role) {
        return role == OrganizationRole.ORG_ADMIN ? Arrays.asList(OrganizationAction.values())
                : List.of(OrganizationAction.READ_ORGANIZATION, OrganizationAction.READ_CATALOG);
    }

    public List<StaffAccess.MemberAction> memberActions(UUID actor, StaffAccess.Member member) {
        var actions = new java.util.ArrayList<StaffAccess.MemberAction>();
        if (member.state() == StaffAccess.MembershipState.REVOKED) return List.of();
        actions.add(StaffAccess.MemberAction.REVOKE);
        if (member.state() == StaffAccess.MembershipState.PENDING) {
            if (!member.userId().equals(actor)) actions.add(StaffAccess.MemberAction.APPROVE);
        } else {
            actions.add(StaffAccess.MemberAction.CHANGE_ROLE);
            if (member.role() == OrganizationRole.MEMBER && !member.userId().equals(actor)) {
                actions.add(StaffAccess.MemberAction.SET_GRANT);
                actions.add(StaffAccess.MemberAction.REVOKE_GRANT);
            }
        }
        return List.copyOf(actions);
    }

    public void requireMemberAction(UUID actor, StaffAccess.Member member, StaffAccess.MemberAction action) {
        if (memberActions(actor, member).contains(action)) return;
        if (member.userId().equals(actor)) throw new AccessDeniedException("Self assignment unavailable");
        throw new AccessFailure(AccessFailure.Kind.CONFLICT);
    }

    public OrganizationAccess requireStore(UUID actor, UUID organization, UUID store, StoreAction action, boolean write) {
        return requireStore(actor, organization, store, action, write, false, false);
    }

    public OrganizationAccess requireStoreIncludingArchived(UUID actor, UUID organization, UUID store, StoreAction action, boolean write) {
        return requireStore(actor, organization, store, action, write, true, false);
    }

    public OrganizationAccess requireTransferStore(UUID actor, UUID organization, UUID store, StoreAction action, boolean write) {
        return requireStore(actor, organization, store, action, write, false, true);
    }

    /**
     * Authorizes a physical receipt or return while holding only a shared store row lock.
     * The same transaction must never upgrade this lock after acquiring participant-store locks.
     */
    public OrganizationAccess requireTransferSettlementStore(UUID actor, UUID organization, UUID store, StoreAction action) {
        var membership = lock(actor, organization, false);
        boolean includeArchived = membership.role() == OrganizationRole.ORG_ADMIN;
        if (!access.transferSettlementStore(organization, store, includeArchived)) throw new OrganizationUnavailableException();
        if (includeArchived && !access.store(organization, store, false)) return membership;
        if (membership.role() == OrganizationRole.ORG_ADMIN) return membership;
        var role = access.storeRole(organization, membership.membershipId(), store, true)
                .orElseThrow(OrganizationUnavailableException::new);
        if (!storeActions(role).contains(action)) throw new AccessDeniedException("Action unavailable");
        return membership;
    }

    /**
     * Provides a transfer-scoped administrator fallback for documented historical custody settlement only.
     * It never grants ordinary archived-store actions. The participant rows are checked and shared-locked in ID order
     * before TransferService acquires its participant and advisory locks.
     */
    public Optional<OrganizationAccess> historicalTransferSettlementAdmin(UUID actor, UUID organization,
            UUID sourceStore, UUID destinationStore, StoreAction action) {
        if (!Set.of(StoreAction.REQUEST_TRANSFER_RETURN, StoreAction.MANAGE_TRANSFER_DISCREPANCIES).contains(action))
            throw new IllegalArgumentException("Only historical transfer settlement actions are supported");
        var membership = lock(actor, organization, false);
        var participants = access.transferParticipantStores(organization, sourceStore, destinationStore);
        if (participants.size() != 2) throw new OrganizationUnavailableException();
        if (participants.stream().allMatch(AccessRepository.TransferParticipantStore::active)) return Optional.empty();
        if (membership.role() != OrganizationRole.ORG_ADMIN) throw new OrganizationUnavailableException();
        return Optional.of(membership);
    }

    public boolean isActiveStore(UUID organization, UUID store) {
        return access.store(organization, store, false);
    }

    private OrganizationAccess requireStore(UUID actor, UUID organization, UUID store, StoreAction action, boolean write,
            boolean includeArchived, boolean sharedStoreLock) {
        var membership = write ? lock(actor, organization, false) : organization(actor, organization);
        boolean available = write && sharedStoreLock ? access.transferStore(organization, store)
                : access.store(organization, store, write, includeArchived && membership.role() == OrganizationRole.ORG_ADMIN);
        if (!available) throw new OrganizationUnavailableException();
        if (membership.role() == OrganizationRole.ORG_ADMIN) return membership;
        var role = access.storeRole(organization, membership.membershipId(), store, write)
                .orElseThrow(OrganizationUnavailableException::new);
        if (!storeActions(role).contains(action)) throw new AccessDeniedException("Action unavailable");
        return membership;
    }

    public List<StoreAction> storeActions(EffectivePermissions permissions, UUID store, boolean active) {
        if (permissions.allStoreActions().contains(StoreAction.READ_STORE)) {
            return active ? permissions.allStoreActions() : List.of(StoreAction.READ_STORE);
        }
        if (!active) throw new OrganizationUnavailableException();
        return permissions.storeGrants().stream().filter(grant -> grant.storeId().equals(store))
                .findFirst().orElseThrow(OrganizationUnavailableException::new).actions();
    }

    public void lockInvitationClaim(UUID actor, UUID organization) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Invitation claims require the command transaction");
        }
        access.lockOrganization(organization, true);
        if (!access.activeAccount(actor)) throw new org.springframework.security.authentication.BadCredentialsException("Account unavailable");
    }

    private OrganizationAccess lock(UUID actor, UUID organization, boolean securityChange) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("Protected writes require the command transaction");
        }
        organization(actor, organization); // Avoid taking locks for foreign identifiers.
        // All security changes take the organization lock first. Store commands share
        // it, then lock their current membership/grant; no lock upgrade is permitted.
        access.lockOrganization(organization, securityChange);
        // A NEW statement after waiting is essential: the pre-lock snapshot can be stale.
        return access.lockMembership(actor, organization).orElseThrow(OrganizationUnavailableException::new);
    }

    private List<StoreAction> storeActions(StoreRole role) {
        return switch(role) {
            case STORE_MANAGER -> List.of(StoreAction.READ_STORE,StoreAction.EDIT_STORE,StoreAction.MANAGE_STORAGE_ZONES,StoreAction.REGISTER_SOURCE_EVIDENCE,StoreAction.MANAGE_STORAGE_LOCATIONS,StoreAction.REGISTER_STORE_LOT,
                    StoreAction.READ_INVENTORY,StoreAction.RECEIVE_STOCK,StoreAction.RESERVE_STOCK,StoreAction.RELEASE_RESERVATION,StoreAction.ADJUST_STOCK,
                    StoreAction.WRITE_OFF_STOCK,StoreAction.QUARANTINE_STOCK,StoreAction.RECORD_SALE,StoreAction.READ_TRANSFERS,
                    StoreAction.REQUEST_TRANSFER,StoreAction.APPROVE_TRANSFER,StoreAction.PICK_TRANSFER,
                    StoreAction.DISPATCH_TRANSFER,StoreAction.CANCEL_TRANSFER,StoreAction.REQUEST_TRANSFER_RETURN,
                    StoreAction.MANAGE_TRANSFER_DISCREPANCIES,
                    StoreAction.MANAGE_INVENTORY_ALLOCATIONS,StoreAction.RECONCILE_INVENTORY,StoreAction.PREPARE_DATA_IMPORT,
                    StoreAction.APPROVE_CUTOVER);
            case INVENTORY_OPERATOR -> List.of(StoreAction.READ_STORE,StoreAction.REGISTER_SOURCE_EVIDENCE,StoreAction.READ_INVENTORY,StoreAction.RECEIVE_STOCK,
                    StoreAction.RESERVE_STOCK,StoreAction.RELEASE_RESERVATION,StoreAction.RECORD_SALE,
                    StoreAction.READ_TRANSFERS,StoreAction.REQUEST_TRANSFER,StoreAction.PICK_TRANSFER,
                    StoreAction.DISPATCH_TRANSFER,StoreAction.REQUEST_TRANSFER_RETURN,StoreAction.QUARANTINE_STOCK,
                    StoreAction.PREPARE_DATA_IMPORT);
            case READ_ONLY_ANALYST -> List.of(StoreAction.READ_STORE,StoreAction.READ_INVENTORY,StoreAction.READ_TRANSFERS);
        };
    }
}
