import { createRootRoute, createRoute, createRouter, lazyRouteComponent } from '@tanstack/react-router'
import { RootLayout } from './root-layout'
import { MissingPage, RouteFailure } from './components/route-failure'
import { SignInPage, SignUpPage } from './features/auth/auth-page'
import { AccountPage } from './features/auth/account-page'
import { MembersPage } from './features/access/members-page'
import { AcceptInvitationPage } from './features/access/accept-invitation-page'
import { StoresPage } from './features/stores/stores-page'
import { StorePage } from './features/stores/store-page'
import { ZonesPage } from './features/configuration/zones-page'
import { LanePage, LanesPage } from './features/configuration/lanes-page'
import { SettingsPage } from './features/organizations/settings-page'
import { InventoryPage } from './features/inventory/inventory-page'

const root = createRootRoute({ component: RootLayout, notFoundComponent: MissingPage, errorComponent: RouteFailure })
const home = createRoute({ getParentRoute: () => root, path: '/', component: lazyRouteComponent(() => import('./features/landing/landing-page'), 'LandingPage') })
const signIn = createRoute({ getParentRoute: () => root, path: '/sign-in', component: SignInPage })
const signUp = createRoute({ getParentRoute: () => root, path: '/sign-up', component: SignUpPage })
const account = createRoute({ getParentRoute: () => root, path: '/account', component: AccountPage })
const operationsOverview = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId', component: lazyRouteComponent(() => import('./features/organizations/operations-overview-page'), 'OperationsOverviewPage') })
const members = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/members', component: MembersPage })
const acceptInvitation = createRoute({ getParentRoute: () => root, path: '/invitations/accept', component: AcceptInvitationPage })
const stores = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/stores', component: StoresPage })
const store = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/stores/$storeId', component: StorePage })
const zones = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/stores/$storeId/storage-zones', component: ZonesPage })
const lanes = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/transport-lanes', component: LanesPage })
const lane = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/transport-lanes/$laneId', component: LanePage })
const settings = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/settings', component: SettingsPage })
const catalog = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/catalog', component: lazyRouteComponent(() => import('./features/catalog/catalog-page'), 'CatalogPage') })
const product = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/catalog/products/$productId', component: lazyRouteComponent(() => import('./features/catalog/catalog-page'), 'ProductPage') })
const lot = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/catalog/lots/$lotId', component: lazyRouteComponent(() => import('./features/catalog/lot-page'), 'LotPage') })
const locations = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/stores/$storeId/storage-locations', component: lazyRouteComponent(() => import('./features/catalog/locations-panel'), 'LocationsPage') })
const inventory = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/stores/$storeId/inventory', component: InventoryPage })
const dataImports = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/data-imports', component: lazyRouteComponent(() => import('./features/data-imports/data-imports-page'), 'DataImportsPage') })
const dataImportRun = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/data-imports/runs/$runId', component: lazyRouteComponent(() => import('./features/data-imports/data-import-run-page'), 'DataImportRunPage') })
const transfers = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/transfers', component: lazyRouteComponent(() => import('./features/transfers/transfers-page'), 'TransfersPage') })
const historicalTransfers = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/transfers/historical', component: lazyRouteComponent(() => import('./features/transfers/transfers-page'), 'HistoricalTransfersPage') })
const transfer = createRoute({ getParentRoute: () => root, path: '/organizations/$organizationId/transfers/$transferId', component: lazyRouteComponent(() => import('./features/transfers/transfers-page'), 'TransfersPage') })

export const router = createRouter({ routeTree: root.addChildren([home, signIn, signUp, account, operationsOverview, members, acceptInvitation, stores, store, zones, lanes, lane, settings, catalog, product, lot, locations, inventory, dataImports, dataImportRun, transfers, historicalTransfers, transfer]) })
