// Demo storefront logic. Vanilla JS, no framework, no build step.
// State: a token in memory (+sessionStorage), the current event, and a cart.

let token = sessionStorage.getItem('token') || null;
let customer = JSON.parse(sessionStorage.getItem('customer') || 'null');
let consistencyToken = null;      // newest write's WAL position (S9 read-your-writes)
let currentEvent = null;          // {id, name, venueName, startsAt, pricingTiers}
let tierColors = {};              // tierId -> css color
let tierPrices = {};              // tierId -> minor units
let cart = { seats: new Map(), standing: new Map() }; // seatId -> price / sectionId -> {qty, price, name}

// ---------- tiny helpers ----------
const $ = (id) => document.getElementById(id);
const money = (minor) => '$' + (minor / 100).toFixed(2);
const fmtDate = (iso) => new Date(iso).toLocaleString(undefined,
    { weekday: 'short', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });

async function api(path, options = {}) {
  const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) };
  if (token) headers['Authorization'] = 'Bearer ' + token;
  // read-your-writes: remember the newest token any write handed us and send it
  // on every call — reads that carry it can never see a past without our booking
  if (consistencyToken) headers['X-Consistency-Token'] = consistencyToken;
  const res = await fetch('/v1' + path, { ...options, headers });
  const minted = res.headers.get('X-Consistency-Token');
  if (minted) consistencyToken = minted;
  const body = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw Object.assign(new Error(body?.message || res.statusText), { status: res.status, body });
  return body;
}

function show(viewId) {
  for (const section of document.querySelectorAll('main > section')) section.classList.add('hidden');
  $(viewId).classList.remove('hidden');
}

function toast(message, kind) {
  const el = $('toast');
  el.textContent = message;
  el.className = kind || '';
  setTimeout(() => el.classList.add('hidden'), 3500);
}

function renderNav() {
  $('nav-login').classList.toggle('hidden', !!token);
  $('nav-logout').classList.toggle('hidden', !token);
  $('nav-bookings').classList.toggle('hidden', !token);
  $('who').classList.toggle('hidden', !token);
  if (customer) $('who').textContent = customer.fullName;
}

// ---------- auth ----------
function showLogin() { show('view-login'); }

async function login() {
  $('login-error').classList.add('hidden');
  try {
    const res = await api('/auth/login', {
      method: 'POST',
      body: JSON.stringify({ email: $('login-email').value, password: $('login-password').value }),
    });
    token = res.token;
    customer = res.customer;
    sessionStorage.setItem('token', token);
    sessionStorage.setItem('customer', JSON.stringify(customer));
    renderNav();
    showEvents();
    toast(`Welcome back, ${customer.fullName}!`, 'ok');
  } catch (e) {
    $('login-error').textContent = e.message;
    $('login-error').classList.remove('hidden');
  }
}

function logout() {
  token = null; customer = null;
  sessionStorage.clear();
  renderNav();
  showEvents();
}

// ---------- events ----------
async function showEvents() {
  show('view-events');
  $('cart').classList.add('hidden');
  // cursor pagination: follow nextCursor until the API says there is no next page
  const events = [];
  let cursor = null;
  do {
    const page = await api('/events?limit=100' + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''));
    events.push(...page.items);
    cursor = page.nextCursor;
  } while (cursor);
  const grid = $('event-grid');
  grid.innerHTML = '';
  for (const ev of events.filter((e) => e.status === 'ON_SALE')) {
    const card = document.createElement('div');
    card.className = 'event-card';
    card.innerHTML = `<h3>${ev.name}</h3>
      <div class="venue">${ev.venueName}</div>
      <div class="date">${fmtDate(ev.startsAt)}</div>`;
    card.onclick = () => showEvent(ev.id);
    grid.appendChild(card);
  }
}

async function showEvent(id) {
  const detail = await api('/events/' + id);
  currentEvent = detail;
  cart = { seats: new Map(), standing: new Map() };

  tierColors = {}; tierPrices = {};
  const palette = ['var(--tier0)', 'var(--tier1)', 'var(--tier2)', 'var(--tier3)'];
  detail.pricingTiers.forEach((tier, i) => {
    tierColors[tier.id] = palette[i % palette.length];
    tierPrices[tier.id] = tier.priceMinorUnits;
  });

  $('ev-name').textContent = detail.name;
  $('ev-meta').textContent = `${detail.venueName} — ${fmtDate(detail.startsAt)}`;
  $('ev-tiers').innerHTML = detail.pricingTiers.map((tier) =>
      `<span class="tier-chip"><span class="tier-dot" style="background:${tierColors[tier.id]}"></span>
       ${tier.name} ${money(tier.priceMinorUnits)}</span>`).join('');

  show('view-event');
  await refreshEvent();
  renderCart();
}

async function refreshEvent() {
  const availability = await api(`/events/${currentEvent.id}/availability`);
  const map = $('seatmap');
  map.innerHTML = '';
  for (const section of availability.sections) {
    const box = document.createElement('div');
    box.className = 'section';
    if (section.kind === 'STANDING') {
      renderStanding(box, section);
    } else {
      renderSeated(box, section);
    }
    map.appendChild(box);
  }
}

function renderSeated(box, section) {
  box.innerHTML = `<h4>${section.name} <span class="count">${section.availableCount} seats left</span></h4>`;
  for (const row of section.rows) {
    const rowEl = document.createElement('div');
    rowEl.className = 'row';
    rowEl.innerHTML = `<span class="row-label">${row.label}</span>`;
    for (const seat of row.seats) {
      const btn = document.createElement('button');
      // HELD = someone's active hold owns it; render like sold, it may come back
      btn.className = 'seat' + (seat.status === 'SOLD' ? ' sold' : seat.status === 'HELD' ? ' held' : '');
      btn.style.background = tierColors[seat.pricingTierId] || 'var(--tier2)';
      btn.title = `${section.name} row ${row.label} seat ${seat.number} — ${money(tierPrices[seat.pricingTierId] || 0)}`;
      if (seat.status === 'AVAILABLE') {
        if (cart.seats.has(seat.id)) btn.classList.add('selected');
        btn.onclick = () => {
          if (cart.seats.has(seat.id)) {
            cart.seats.delete(seat.id);
            btn.classList.remove('selected');
          } else {
            cart.seats.set(seat.id, {
              price: tierPrices[seat.pricingTierId] || 0,
              label: `${section.name} ${row.label}-${seat.number}`,
            });
            btn.classList.add('selected');
          }
          renderCart();
        };
      }
      rowEl.appendChild(btn);
    }
    box.appendChild(rowEl);
  }
}

function renderStanding(box, section) {
  const s = section.standing;
  const pct = Math.round((s.sold / s.capacity) * 100);
  // each standing section carries its own price — straight from the availability API
  const price = s.priceMinorUnits;
  box.innerHTML = `
    <h4>${section.name} — standing <span class="count">${s.remaining} of ${s.capacity} left</span></h4>
    <div class="standing-bar"><div class="standing-fill" style="width:${pct}%"></div></div>
    <div class="standing-controls">
      <label>Tickets <input id="standing-qty-${section.id}" type="number" min="0" max="10"
        value="${cart.standing.get(section.id)?.qty || 0}"></label>
      <span class="muted small">${money(price)} each</span>
    </div>`;
  box.querySelector('input').onchange = (e) => {
    const qty = Math.max(0, Math.min(10, Number(e.target.value) || 0));
    if (qty === 0) cart.standing.delete(section.id);
    else cart.standing.set(section.id, { qty, price, name: section.name });
    renderCart();
  };
}

// ---------- cart & checkout ----------
function renderCart() {
  const lines = [];
  let total = 0;
  for (const [, line] of cart.seats) {
    lines.push(`<li><span>Seat ${line.label}</span><span>${money(line.price)}</span></li>`);
    total += line.price;
  }
  for (const [, line] of cart.standing) {
    lines.push(`<li><span>${line.name} × ${line.qty}</span><span>${money(line.qty * line.price)}</span></li>`);
    total += line.qty * line.price;
  }
  $('cart-lines').innerHTML = lines.join('');
  $('cart-total').textContent = money(total);
  $('cart-error').classList.add('hidden');
  $('cart').classList.toggle('hidden', lines.length === 0);
}

async function pay() {
  if (!token) { showLogin(); return; }
  const payload = {
    seatIds: [...cart.seats.keys()],
    standing: [...cart.standing.entries()].map(([sectionId, line]) => ({ sectionId: Number(sectionId), quantity: line.qty })),
  };
  const btn = $('pay-btn');
  btn.disabled = true;
  btn.textContent = 'Charging…';
  try {
    const confirmation = await api(`/events/${currentEvent.id}/bookings`, {
      method: 'POST', body: JSON.stringify(payload),
    });
    toast(`Booking #${confirmation.bookingId} confirmed — ${money(confirmation.totalMinorUnits)}`, 'ok');
    cart = { seats: new Map(), standing: new Map() };
    renderCart();
    await refreshEvent();
  } catch (e) {
    if (e.status === 401) { showLogin(); return; }
    $('cart-error').textContent = e.body?.code === 'SEAT_ALREADY_SOLD'
        ? 'Someone beat you to one of those seats. Refresh and pick again.'
        : e.message;
    $('cart-error').classList.remove('hidden');
    if (e.body?.code === 'SEAT_ALREADY_SOLD') await refreshEvent();
  } finally {
    btn.disabled = false;
    btn.textContent = 'Pay now';
  }
}

// ---------- my bookings ----------
async function showMyBookings() {
  show('view-bookings');
  $('cart').classList.add('hidden');
  const bookings = await api('/me/bookings');
  $('bookings-list').innerHTML = bookings.length === 0
      ? '<p class="muted">No tickets yet.</p>'
      : bookings.map((b) => `
        <div class="booking-row">
          <div>
            <strong>${b.eventName}</strong>
            <div class="muted small">${b.venueName} — ${fmtDate(b.startsAt)}</div>
          </div>
          <div class="muted small">${b.seatCount} seat(s), ${b.standingCount} standing</div>
          <div><span class="badge ${b.status}">${b.status}</span></div>
          <strong>${money(b.totalMinorUnits)}</strong>
        </div>`).join('');
}

// ---------- boot ----------
renderNav();
showEvents();
