const billingFilters = document.querySelector('#billing-filters');
const billingPeriod = document.querySelector('#billing-period');
const billingSearch = document.querySelector('#billing-search');
const billingStatus = document.querySelector('#billing-status');
const billingRows = [...document.querySelectorAll('[data-billing-row]')];
const { currentMonth, period } = billingFilters.dataset;

function normalizeBillingSearch(value) {
    return (value || '').normalize('NFD').replace(/\p{M}/gu, '').toLocaleLowerCase('es-AR').trim();
}

const months = new Set([currentMonth, period, ...billingRows.map(row => row.dataset.date?.slice(0, 7))]);
const monthFormatter = new Intl.DateTimeFormat('es-AR', { year: 'numeric', month: 'long', timeZone: 'UTC' });
billingPeriod.replaceChildren();
[...months].filter(value => /^\d{4}-\d{2}$/.test(value)).sort().reverse().forEach(value => {
    billingPeriod.add(new Option(monthFormatter.format(new Date(value + '-01T00:00:00Z')), value));
});
billingPeriod.add(new Option('Todos los meses', 'todos'));
billingPeriod.value = period;

function matchesBillingStatus(row) {
    const { billingRow, validated, partial } = row.dataset;
    const pending = billingRow === 'pending';
    switch (billingStatus.value) {
        case 'validated': return pending && validated === 'true';
        case 'unverified': return pending && validated === 'false';
        case 'ready': return pending && validated === 'true' && partial === 'false';
        case 'partial': return pending && partial === 'true';
        case 'issued': return !pending;
        default: return true;
    }
}

function applyBillingFilters() {
    const counts = { pending: 0, issued: 0 };
    const query = normalizeBillingSearch(billingSearch.value);
    for (const row of billingRows) {
        const { billingRow, date, name, code } = row.dataset;
        const visible = (billingPeriod.value === 'todos' || date?.slice(0, 7) === billingPeriod.value)
            && (normalizeBillingSearch(name).includes(query) || normalizeBillingSearch(code).includes(query))
            && matchesBillingStatus(row);
        row.classList.toggle('d-none', !visible);
        if (visible) counts[billingRow]++;
    }
    for (const [section, count] of Object.entries(counts)) {
        document.querySelector(`[data-billing-table="${section}"]`).classList.toggle('d-none', count === 0);
        document.querySelector(`[data-billing-empty="${section}"]`).classList.toggle('d-none', count > 0);
    }
}

billingPeriod.addEventListener('change', () => {
    document.querySelectorAll('input[name="periodo"]').forEach(input => {
        input.value = billingPeriod.value;
        input.defaultValue = billingPeriod.value;
    });
    applyBillingFilters();
});
billingSearch.addEventListener('input', applyBillingFilters);
billingStatus.addEventListener('change', applyBillingFilters);
document.querySelectorAll('[data-billing-cancel]').forEach(button => {
    button.addEventListener('click', () => {
        button.form.reset();
        const editor = button.closest('details');
        editor.open = false;
        editor.querySelector('summary').focus();
    });
});
applyBillingFilters();
