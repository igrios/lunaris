(() => {
    const byId = id => document.getElementById(id);
    const badge = byId('connStatus');
    const notice = byId('inboxNotice');
    const search = byId('inboxSearch');
    const filters = byId('inboxFilters');
    let filter = filters.dataset.filter;
    let page = Number(byId('monitorBody').dataset.page);
    let refreshing = false;
    let pending = false;
    let timer;
    const editing = () => document.querySelector('.special-trip-editor[open]');
    const params = () => new URLSearchParams({filter, q: search.value, page}).toString();

    function updateControls() {
        filters.querySelectorAll('button').forEach(button => {
            const selected = button.dataset.filter === filter;
            button.classList.toggle('active', selected);
            button.setAttribute('aria-pressed', String(selected));
        });
        byId('previousPage').disabled = !page;
        byId('nextPage').disabled = byId('monitorBody').dataset.next !== 'true';
        byId('pageNumber').textContent = 'Página ' + (page + 1);
    }

    async function refreshRows() {
        pending = true;
        if (refreshing) return;
        refreshing = true;
        try {
            while (pending) {
                if (editing()) {
                    notice.textContent = 'Hay cambios pendientes. Se mostrarán al cerrar o guardar la solicitud.';
                    return;
                }
                pending = false;
                const query = params();
                const response = await fetch('/admin/bot/monitor/rows?' + query);
                if (!response.ok || response.redirected) throw new Error('No se pudo actualizar el monitor');
                const html = document.createElement('table');
                html.innerHTML = await response.text();
                const rows = html.querySelector('#monitorBody');
                if (!rows) throw new Error('Respuesta inválida del monitor');
                if (editing() || query !== params()) {
                    pending = true;
                    continue;
                }
                if (page && !rows.querySelector('button[data-action]')) {
                    page = 0;
                    pending = true;
                    continue;
                }
                byId('monitorBody').replaceWith(rows);
                notice.textContent = '';
                updateControls();
            }
        } catch (error) {
            notice.textContent = error.message;
        } finally { refreshing = false; }
    }

    updateControls();
    search.addEventListener('input', () => {
        clearTimeout(timer);
        page = 0;
        timer = setTimeout(refreshRows, 250);
    });
    filters.addEventListener('click', event => {
        const button = event.target.closest('button');
        if (!button) return;
        filter = button.dataset.filter;
        page = 0;
        updateControls();
        refreshRows();
    });
    byId('previousPage').onclick = () => { page = Math.max(0, page - 1); refreshRows(); };
    byId('nextPage').onclick = () => { page++; refreshRows(); };
    document.addEventListener('click', async event => {
        const button = event.target.closest('#monitorBody button[data-session-id], #monitorBody button[data-action]');
        if (!button) return;
        button.disabled = true;
        try {
            const headers = {};
            const csrf = document.querySelector('meta[name="_csrf"]');
            if (csrf) headers[document.querySelector('meta[name="_csrf_header"]').content] = csrf.content;
            const {action, conversation, seen, sessionId, paused} = button.dataset;
            const path = action ? 'conversations/' + conversation + '/' + action : 'pause';
            const body = new URLSearchParams();
            if (!action) {
                body.set('id', sessionId);
                body.set('paused', paused);
            } else if (seen) body.set('seen', seen);
            const response = await fetch('/admin/bot/monitor/' + path, {method: 'POST', headers, body});
            if (response.status === 409) {
                await refreshRows();
                throw new Error('Llegó otro mensaje. Revisá el chat antes de resolverlo.');
            }
            if (response.status !== 204) throw new Error('No se pudo actualizar la conversación.');
            await refreshRows();
        } catch (error) { alert(error.message); }
        finally { button.disabled = false; }
    });
    document.addEventListener('toggle', event => {
        if (event.target.matches?.('.special-trip-editor') && !event.target.open) refreshRows();
    }, true);
    function connect() {
        const stomp = Stomp.over(new SockJS('/chat-websocket'));
        stomp.debug = null;
        stomp.connect({}, () => {
            badge.textContent = 'Sistema en Vivo';
            badge.className = 'badge bg-success';
            stomp.subscribe('/topic/bot-monitor', refreshRows);
            stomp.subscribe('/topic/system-alerts', refreshRows);
            refreshRows();
        }, () => {
            badge.textContent = 'Reconectando…';
            badge.className = 'badge bg-warning';
            setTimeout(connect, 3000);
        });
    }
    connect();
})();
