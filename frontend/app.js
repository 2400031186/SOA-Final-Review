const byId = (id) => document.getElementById(id);
const tokenKey = 'recurringflex.accessToken';
const authForm = byId('auth-form');
const planForm = byId('plan-form');
const planDialog = byId('plan-dialog');
const views = new Map([['overview', 'Overview'], ['subscriptions', 'Subscriptions'], ['plans', 'Plans'], ['account', 'Account']]);
const navLinks = document.querySelectorAll('.navigation [data-view]');
const searchField = byId('subscription-search');
const iconPaths = {
  renew: 'M3 10V6h12a4 4 0 0 1 4 4v8M0 9l3-3 3 3M21 14v4H9a4 4 0 0 1-4-4v-2m13 3 3 3 3-3',
  grid: 'M4 4h6v6H4zm10 0h6v6h-6zM4 14h6v6H4zm10 0h6v6h-6z',
  layers: 'm12 3 9 5-9 5-9-5zm-9 9 9 5 9-5M3 16l9 5 9-5',
  person: 'M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2M16 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  chevron: 'm9 6 6 6-6 6',
  arrow: 'M4 12h15m-6-6 6 6-6 6',
  external: 'M6 18 18 6M8 6h10v10',
  plus: 'M12 5v14M5 12h14',
  refresh: 'M20 10a8 8 0 0 0-13.8-4.8L4 8m0-5v5h5m-5 6a8 8 0 0 0 13.8 4.8L20 16m0 5v-5h-5',
  calendar: 'M4 5h16v16H4zM7 3v4m10-4v4M4 10h16m-12 4h.01M12 14h.01m4 0h.01M8 17h.01M12 17h.01',
  'calendar-clock': 'M13 20H5V5h14v6M8 3v4m8-4v4M5 9h14m2 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Zm-4-2v2l1 1',
  shield: 'M12 22s7-3 7-10V6l-7-3-7 3v6c0 7 7 10 7 10Zm-3-10 2 2 4-4',
  clock: 'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0ZM12 6v6h4',
  gauge: 'M4.8 18a9 9 0 1 1 14.4 0M12 13l5-4m-5 4h.01',
  card: 'M3 6h18v12H3zM3 10h18',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 5 5',
};

function drawIcon(container) {
  const namespace = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(namespace, 'svg');
  const path = document.createElementNS(namespace, 'path');
  for (const [name, value] of Object.entries({
    viewBox: '0 0 24 24', class: 'icon', 'aria-hidden': 'true', fill: 'none',
    stroke: 'currentColor', 'stroke-width': '1.8', 'stroke-linecap': 'round', 'stroke-linejoin': 'round',
  })) svg.setAttribute(name, value);
  path.setAttribute('d', iconPaths[container.dataset.icon]);
  svg.append(path);
  container.append(svg);
}

function icon(name) {
  const container = element('span');
  container.dataset.icon = name;
  drawIcon(container);
  return container;
}

function link(text, view, className, trailingIcon) {
  const control = element('a', text, className);
  control.href = '#' + view;
  if (trailingIcon) control.append(icon(trailingIcon));
  return control;
}

const state = {
  token: sessionStorage.getItem(tokenKey),
  profile: null,
  view: 'overview',
  previousView: 'overview',
  query: '',
  status: 'ALL',
  recordsLoaded: false,
  plans: [],
  subscriptions: [],
  registering: false,
  loading: false,
};

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function button(text, handler, className) {
  const control = element('button', text, className);
  control.type = 'button';
  control.addEventListener('click', handler);
  return control;
}

function showNotice(message = '', error = false) {
  const notice = byId('notice');
  notice.hidden = !message;
  notice.textContent = message;
  notice.classList.toggle('error', error);
}

function setToken(token) {
  state.token = token;
  if (token) sessionStorage.setItem(tokenKey, token);
  else sessionStorage.removeItem(tokenKey);
}

function signOut(message = '') {
  setToken(null);
  state.profile = null;
  state.loading = false;
  state.plans = [];
  state.subscriptions = [];
  state.recordsLoaded = false;
  state.query = '';
  state.status = 'ALL';
  searchField.value = '';
  if (planDialog.open) planDialog.close();
  render();
  showNotice(message);
}

async function api(path, { method = 'GET', body, authenticated = true } = {}) {
  const headers = { Accept: 'application/json' };
  const token = authenticated ? state.token : null;
  if (token) headers.Authorization = 'Bearer ' + token;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch('/api' + path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const data = await response.json().catch(() => null);
  if (!response.ok) {
    if (response.status === 401 && token && token === state.token) {
      signOut('Your session ended. Sign in again to continue.');
    }
    throw new Error(data?.detail || data?.message || 'Request failed (' + response.status + ').');
  }
  return data;
}

function setAuthMode(registering) {
  state.registering = registering;
  const label = registering ? 'Create account' : 'Sign in';
  byId('auth-title').textContent = label;
  byId('auth-submit').textContent = label;
  byId('auth-switch').textContent = registering ? 'Back to sign in' : 'Create an account';
  byId('display-name-field').hidden = !registering;
  authForm.elements.displayName.required = registering;
  authForm.elements.password.minLength = registering ? 12 : 0;
  authForm.elements.password.autocomplete = registering ? 'new-password' : 'current-password';
}

function period(seconds) {
  for (const [unit, length] of [['day', 86400], ['hour', 3600], ['minute', 60], ['second', 1]]) {
    if (seconds % length === 0) {
      const count = seconds / length;
      return 'every ' + count + ' ' + unit + (count === 1 ? '' : 's');
    }
  }
}

function dateTime(value) {
  if (!value) return '—';
  return new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })
    .format(new Date(value));
}

function details(rows) {
  const list = element('dl');
  for (const [label, value] of rows) {
    const group = element('div');
    group.append(element('dt', label), element('dd', value));
    list.append(group);
  }
  return list;
}

function billingInputs(autoRenew = false, method = 'MOCK_APPROVE', locked = false) {
  const fields = element('div', null, 'billing-fields');
  const renewal = element('input');
  renewal.type = 'checkbox';
  renewal.checked = autoRenew;
  renewal.disabled = locked;
  const toggle = element('label', 'Automatic renewal', 'toggle');
  toggle.prepend(renewal);

  const paymentMethod = element('select');
  paymentMethod.disabled = locked;
  for (const [value, label] of [['MOCK_APPROVE', 'Mock approval'], ['MOCK_DECLINE', 'Mock decline']]) {
    const option = element('option', label);
    option.value = value;
    paymentMethod.append(option);
  }
  paymentMethod.value = method;
  const payment = element('label', 'Payment method');
  payment.append(paymentMethod);
  fields.append(payment, toggle);
  return {
    fields,
    values: () => ({ autoRenew: renewal.checked, paymentMethod: paymentMethod.value }),
  };
}

function cardHeader(title, label, kind) {
  const header = element('div', null, 'card-heading');
  header.append(element('h2', title));
  if (label) header.append(element('span', label, 'badge ' + kind));
  return header;
}

function renewSubscription(subscription) {
  return api('/subscriptions/' + subscription.id + '/renew', {
    method: 'POST',
    body: { expectedPeriodEnd: subscription.currentPeriodEnd },
  });
}

function planCard(plan) {
  const card = element('article', null, 'panel card');
  const money = new Intl.NumberFormat(undefined, { style: 'currency', currency: plan.currency });
  const price = element('p', money.format(plan.amount), 'price');
  price.append(' ', element('small', period(plan.billingIntervalSeconds)));
  card.append(cardHeader(plan.name, plan.currency, ''), price, element('p', plan.description, 'description'));

  const existing = state.subscriptions.find((subscription) => subscription.planId === plan.id);
  if (!existing) {
    const billing = billingInputs();
    card.append(billing.fields, button('Purchase plan', (event) => update(
      event.currentTarget,
      () => api('/subscriptions', { method: 'POST', body: { planId: plan.id, ...billing.values() } }),
      'Plan purchased and added to your subscriptions.',
      'subscriptions',
    )));
  } else if (existing.status === 'CANCELLED') {
    card.append(element('span', 'Subscription cancelled', 'badge cancelled'));
  } else {
    const label = existing.status === 'EXPIRED' ? 'Purchase again' : 'Renew plan';
    card.append(
      element('p', 'Your saved billing terms and payment method apply.', 'description'),
      button(label, (event) => update(
        event.currentTarget,
        () => renewSubscription(existing),
        'Subscription renewed.',
        'subscriptions',
      )),
    );
  }

  if (state.profile.role === 'ADMIN') {
    const actions = element('div', null, 'actions admin-actions');
    actions.append(
      button('Edit plan', () => openPlan(plan), 'secondary'),
      button('Retire plan', (event) => {
        if (!window.confirm('Retire ' + plan.name + '?')) return;
        void update(event.currentTarget, () => api('/plans/' + plan.id, { method: 'DELETE' }), 'Plan retired.');
      }, 'danger'),
    );
    card.append(actions);
  }
  return card;
}

function subscriptionCard(subscription, plan) {
  const card = element('article', null, 'panel card');
  const status = subscription.status.toLowerCase();
  const title = plan?.name || 'Plan ' + subscription.planId;
  card.append(
    cardHeader(title, status.charAt(0).toUpperCase() + status.slice(1), status),
    details([
      ['Paid access', subscription.accessActive ? 'Available' : 'Ended'],
      ['Period starts', dateTime(subscription.currentPeriodStart)],
      ['Paid through', dateTime(subscription.currentPeriodEnd)],
    ]),
  );

  const cancelled = subscription.status === 'CANCELLED';
  const billing = billingInputs(subscription.autoRenew, subscription.paymentMethod, cancelled);
  card.append(billing.fields);
  if (cancelled) return card;

  const path = '/subscriptions/' + subscription.id;
  const actions = element('div', null, 'actions');
  actions.append(
    button('Save billing', (event) => update(
      event.currentTarget,
      () => api(path + '/billing', { method: 'PUT', body: billing.values() }),
      'Billing preferences saved.',
    )),
    button('Renew now', (event) => update(
      event.currentTarget,
      () => renewSubscription(subscription),
      'Subscription renewed.',
    ), 'secondary'),
    button('Cancel subscription', (event) => {
      if (!window.confirm('Cancel ' + title + '? Paid access continues until the current period ends.')) return;
      void update(event.currentTarget, () => api(path + '/cancel', { method: 'POST' }), 'Subscription cancelled.');
    }, 'danger'),
  );
  card.append(actions);
  return card;
}

function emptyState(message, control) {
  const empty = element('div', null, 'empty');
  empty.append(icon('card'), element('p', message));
  if (control) empty.append(control);
  return empty;
}

function planFor(subscription) {
  return state.plans.find((plan) => plan.id === subscription.planId);
}

function subscriptionTitle(subscription) {
  return planFor(subscription)?.name || 'Plan ' + subscription.planId;
}

function statusBadge(status) {
  const name = status.toLowerCase();
  return element('span', name[0].toUpperCase() + name.slice(1), 'badge ' + name);
}

function changeView(view) {
  if (state.view === view) return;
  if (view === 'account') state.previousView = state.view;
  state.view = view;
  render();
  window.scrollTo(0, 0);
}

function showView(view) {
  if (location.hash !== '#' + view) location.hash = view;
  changeView(view);
}

function syncView() {
  const view = location.hash.slice(1);
  if (!views.has(view)) {
    history.replaceState(null, '', '#overview');
    changeView('overview');
    return;
  }
  changeView(view);
}

function renderShell() {
  document.body.dataset.view = state.view;
  for (const view of views.keys()) byId('view-' + view).hidden = view !== state.view;
  for (const control of navLinks) {
    if (control.dataset.view === state.view) control.setAttribute('aria-current', 'page');
    else control.removeAttribute('aria-current');
  }

  const signedIn = Boolean(state.profile);
  byId('workspace-header').hidden = signedIn && state.view === 'overview';
  byId('current-page').textContent = views.get(state.view);
  const status = byId('data-status');
  status.classList.toggle('live', state.recordsLoaded);
  status.lastChild.textContent = signedIn
    ? (state.recordsLoaded ? 'Live data' : state.loading ? 'Connecting' : 'Data unavailable')
    : 'Preview';
  byId('refresh').hidden = !signedIn;
  byId('refresh').disabled = state.loading;

  const account = byId('header-account');
  account.className = signedIn ? 'avatar' : 'button secondary';
  const initials = state.profile?.displayName.trim().split(/\s+/).slice(0, 2).map((part) => [...part][0]).join('');
  account.textContent = signedIn ? initials.toLocaleUpperCase() : 'Sign in';
  account.setAttribute('aria-label', signedIn ? 'Account' : 'Sign in');
}

function renderLifecycle(active, expired, cancelled) {
  const total = active + expired + cancelled;
  byId('lifecycle-total').textContent = total;
  byId('lifecycle-active').textContent = active;
  byId('lifecycle-expired').textContent = expired;
  byId('lifecycle-cancelled').textContent = cancelled;
  const ring = byId('lifecycle-ring');
  if (!total) {
    ring.style.removeProperty('background');
    return;
  }
  const activeEnd = active / total * 100;
  const expiredEnd = (active + expired) / total * 100;
  ring.style.background = 'conic-gradient(#44a486 0 ' + activeEnd + '%, #dfb360 ' + activeEnd + '% ' +
    expiredEnd + '%, #a2aeb9 ' + expiredEnd + '% 100%)';
}

function renderOverview() {
  const now = Date.now();
  const active = state.subscriptions.filter((subscription) => subscription.status === 'ACTIVE');
  const scheduled = active
    .filter((subscription) => subscription.autoRenew && Date.parse(subscription.currentPeriodEnd) > now)
    .sort((left, right) => Date.parse(left.currentPeriodEnd) - Date.parse(right.currentPeriodEnd));
  const upcoming = scheduled.filter((subscription) => Date.parse(subscription.currentPeriodEnd) <= now + 30 * 86400000);
  const expired = state.subscriptions.filter((subscription) => subscription.status === 'EXPIRED').length;
  const cancelled = state.subscriptions.filter((subscription) => subscription.status === 'CANCELLED').length;
  const next = scheduled[0];
  const initialLoad = Boolean(state.profile) && !state.recordsLoaded;
  const loading = initialLoad && state.loading;

  byId('renewal-title').textContent = loading ? 'Loading renewals?'
    : initialLoad ? 'Renewal data unavailable'
    : next ? dateTime(next.currentPeriodEnd) : 'No renewals scheduled';
  byId('renewal-description').textContent = next ? subscriptionTitle(next)
    : initialLoad ? 'Check your subscriptions for the latest renewal information.'
    : 'Plans with automatic billing will appear here.';
  const action = byId('renewal-action');
  action.replaceChildren(next || initialLoad ? 'View subscriptions' : 'Browse plans', icon('arrow'));
  action.href = next || initialLoad ? '#subscriptions' : '#plans';

  byId('active-count').textContent = initialLoad ? '?' : active.length;
  byId('upcoming-count').textContent = initialLoad ? '?' : upcoming.length;
  byId('expired-count').textContent = initialLoad ? '?' : expired;
  renderLifecycle(active.length, expired, cancelled);

  const recent = byId('overview-subscriptions');
  if (!state.subscriptions.length) {
    recent.replaceChildren(emptyState(loading ? 'Loading subscriptions?'
      : initialLoad ? 'Subscription data unavailable.' : "You haven't activated a plan yet."));
    return;
  }
  const list = element('ul', null, 'overview-list');
  for (const subscription of state.subscriptions.slice(0, 4)) {
    const item = element('li');
    item.append(
      element('strong', subscriptionTitle(subscription)),
      element('small', 'Paid through ' + dateTime(subscription.currentPeriodEnd)),
      statusBadge(subscription.status),
    );
    list.append(item);
  }
  recent.replaceChildren(list);
}

function clearFilters() {
  state.query = '';
  state.status = 'ALL';
  searchField.value = '';
  renderSubscriptions();
}

function renderSubscriptions() {
  for (const control of byId('status-filters').querySelectorAll('button')) {
    control.setAttribute('aria-pressed', control.dataset.status === state.status);
  }
  const records = byId('subscription-records');
  if (state.profile && !state.recordsLoaded) {
    records.replaceChildren(emptyState(state.loading ? 'Loading subscriptions?' : 'Subscription data unavailable.'));
    return;
  }
  const query = state.query.trim().toLocaleLowerCase();
  const matching = state.subscriptions.filter((subscription) =>
    (state.status === 'ALL' || subscription.status === state.status) &&
    subscriptionTitle(subscription).toLocaleLowerCase().includes(query),
  );
  if (matching.length) {
    records.replaceChildren(...matching.map((subscription) => subscriptionCard(subscription, planFor(subscription))));
  } else if (query || state.status !== 'ALL') {
    records.replaceChildren(emptyState('No subscriptions match your filters.',
      button('Clear filters', clearFilters, 'secondary')));
  } else {
    records.replaceChildren(emptyState("You haven't activated a plan yet.",
      link('Browse plans', 'plans', 'button secondary', 'arrow')));
  }
}

function renderPlans() {
  const records = byId('plan-records');
  byId('new-plan').hidden = state.profile?.role !== 'ADMIN';
  byId('new-plan').disabled = state.loading;
  if (!state.profile) {
    records.replaceChildren(emptyState('Sign in to browse available plans.', link('Sign in', 'account', 'button')));
  } else if (!state.recordsLoaded) {
    records.replaceChildren(emptyState(state.loading ? 'Loading plans?' : 'Plan data unavailable.'));
  } else if (!state.plans.length) {
    records.replaceChildren(emptyState('No plans available.'));
  } else {
    records.replaceChildren(...state.plans.map(planCard));
  }
}

function renderAccount() {
  const signedIn = Boolean(state.profile);
  authForm.hidden = signedIn;
  byId('account-details').hidden = !signedIn;
  if (!signedIn) return;
  byId('account-name').textContent = state.profile.displayName;
  byId('account-email').textContent = state.profile.email;
  byId('account-role').textContent = state.profile.role === 'ADMIN' ? 'Administrator' : 'Member';
}

const renderView = new Map([
  ['overview', renderOverview],
  ['subscriptions', renderSubscriptions],
  ['plans', renderPlans],
  ['account', renderAccount],
]);

function render() {
  renderShell();
  renderView.get(state.view)();
}

async function loadRecords() {
  const token = state.token;
  const [plans, subscriptions] = await Promise.all([api('/plans'), api('/subscriptions')]);
  if (state.token !== token) return;
  state.plans = plans;
  state.subscriptions = subscriptions;
  state.recordsLoaded = true;
}

async function openDashboard() {
  const token = state.token;
  state.loading = true;
  try {
    const profile = await api('/users/me');
    if (state.token !== token) return;
    state.profile = profile;
    render();
    await loadRecords();
  } finally {
    if (state.token === token) {
      state.loading = false;
      render();
    }
  }
}

async function update(control, action, message, view) {
  if (state.loading) return;
  const token = state.token;
  state.loading = true;
  control.disabled = true;
  byId('refresh').disabled = true;
  showNotice();
  let saved = false;
  try {
    await action();
    if (state.token !== token) return;
    saved = true;
    if (state.profile) await loadRecords();
    if (view && state.token === token) {
      if (view === 'subscriptions') clearFilters();
      showView(view);
    }
    if (state.token === token) showNotice(message);
  } catch (error) {
    if (state.token === token && state.profile) {
      showNotice(saved ? message + ' Refresh to load the latest records. ' + error.message : error.message, true);
    }
  } finally {
    if (state.token === token) {
      state.loading = false;
      control.disabled = false;
      render();
    }
  }
}

function openPlan(plan) {
  planForm.reset();
  const error = byId('plan-error');
  error.hidden = true;
  error.textContent = '';
  planForm.dataset.id = plan?.id || '';
  byId('plan-dialog-title').textContent = plan ? 'Edit plan' : 'Create plan';
  if (plan) {
    for (const field of ['name', 'description', 'amount', 'currency', 'billingIntervalSeconds']) {
      planForm.elements.namedItem(field).value = plan[field];
    }
  }
  planDialog.showModal();
}

byId('auth-switch').addEventListener('click', () => {
  showNotice();
  setAuthMode(!state.registering);
});
authForm.addEventListener('submit', async (event) => {
  event.preventDefault();
  const values = new FormData(authForm);
  const credentials = { email: values.get('email'), password: values.get('password') };
  const registering = state.registering;
  const submit = byId('auth-submit');
  const switchMode = byId('auth-switch');
  submit.disabled = true;
  switchMode.disabled = true;
  showNotice();
  try {
    if (registering) {
      await api('/auth/register', {
        method: 'POST',
        body: { ...credentials, displayName: values.get('displayName') },
        authenticated: false,
      });
      setAuthMode(false);
    }
    const { accessToken } = await api('/auth/login', {
      method: 'POST', body: credentials, authenticated: false,
    });
    setToken(accessToken);
    authForm.reset();
    await openDashboard();
    if (state.profile && state.view === 'account') showView(state.previousView);
  } catch (error) {
    showNotice(error.message, true);
  } finally {
    submit.disabled = false;
    switchMode.disabled = false;
  }
});

byId('sign-out').addEventListener('click', () => signOut());
searchField.addEventListener('input', () => {
  state.query = searchField.value;
  renderSubscriptions();
});
byId('status-filters').addEventListener('click', (event) => {
  const control = event.target.closest('button[data-status]');
  if (!control) return;
  state.status = control.dataset.status;
  renderSubscriptions();
});
window.addEventListener('hashchange', syncView);
byId('refresh').addEventListener('click', (event) => update(event.currentTarget, loadRecords, 'Dashboard refreshed.'));
byId('new-plan').addEventListener('click', () => {
  if (!state.loading) openPlan();
});
byId('close-plan').addEventListener('click', () => planDialog.close());
planForm.addEventListener('submit', async (event) => {
  event.preventDefault();
  if (state.loading) return;
  const submit = planForm.querySelector('[type=submit]');
  const error = byId('plan-error');
  const body = Object.fromEntries(new FormData(planForm));
  body.amount = Number(body.amount);
  body.billingIntervalSeconds = Number(body.billingIntervalSeconds);
  const id = planForm.dataset.id;

  state.loading = true;
  submit.disabled = true;
  error.hidden = true;
  showNotice();
  try {
    await api('/plans' + (id ? '/' + id : ''), { method: id ? 'PUT' : 'POST', body });
    planDialog.close();
    const savedMessage = id ? 'Plan updated.' : 'Plan created.';
    try {
      if (state.profile) await loadRecords();
      if (state.profile) showNotice(savedMessage);
    } catch (refreshError) {
      if (state.profile) showNotice(savedMessage + ' Refresh to load the latest plans. ' + refreshError.message, true);
    }
  } catch (requestError) {
    error.textContent = requestError.message;
    error.hidden = false;
  } finally {
    state.loading = false;
    submit.disabled = false;
    render();
  }
});

document.querySelectorAll('[data-icon]').forEach(drawIcon);
syncView();
render();

if (state.token) {
  openDashboard().catch((error) => {
    if (state.token) showNotice(error.message, true);
  });
}
