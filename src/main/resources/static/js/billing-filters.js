const issuedPeriod = document.querySelector('#issued-period');
const billingPeriod = document.querySelector('#billing-period');
const billingSearch = document.querySelector('#billing-search');
const billingStatus = document.querySelector('#billing-status');
const billingRows = [...document.querySelectorAll('[data-billing-row]')];


function normalizeBillingSearch(value) {
    return (value || '').normalize('NFD').replace(/\p{M}/gu, '').toLocaleLowerCase('es-AR').trim();
}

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
        const { billingRow, name, code } = row.dataset;
        const visible = (normalizeBillingSearch(name).includes(query) || normalizeBillingSearch(code).includes(query))
            && matchesBillingStatus(row);
        row.classList.toggle('d-none', !visible);
        if (visible) counts[billingRow]++;
    }
    for (const [section, count] of Object.entries(counts)) {
        document.querySelector(`[data-billing-table="${section}"]`).classList.toggle('d-none', count === 0);
        document.querySelector(`[data-billing-empty="${section}"]`).classList.toggle('d-none', count > 0);
    }
}

function changePeriod() {
    const url = new URL(window.location.href);
    url.searchParams.set('periodo', billingPeriod.value);
    url.searchParams.set('emision', issuedPeriod.value);
    window.location.assign(url);
}
billingPeriod.addEventListener('change', changePeriod);
issuedPeriod.addEventListener('change', changePeriod);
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
