import { apiFetch, apiGet, apiPost } from './apiClient';

export const incidentApi = {
  getActiveIncidents: (building) => {
    const query = building ? `?building=${encodeURIComponent(building)}` : '';
    return apiGet(`/api/incidents/active${query}`);
  },

  getIncidents: (building, status) => {
    const query = new URLSearchParams();
    if (building) query.append('building', building);
    if (status) query.append('status', status);
    const queryString = query.toString() ? `?${query.toString()}` : '';
    return apiGet(`/api/incidents${queryString}`);
  },

  searchIncidents: (params = {}) => {
    const query = new URLSearchParams();
    Object.entries(params).forEach(([key, value]) => {
      if (value !== undefined && value !== null && value !== '') {
        query.append(key, value);
      }
    });
    const queryString = query.toString() ? `?${query.toString()}` : '';
    return apiGet(`/api/incidents/search${queryString}`);
  },

  getAreaOptions: () => apiGet('/api/incidents/area-options'),

  claimIncident: (id) => apiPost(`/api/incidents/${id}/claim`),

  confirmOnSite: (id, image, reason) => {
    const body = new FormData();
    body.append('image', image);
    body.append('reason', reason);
    return apiFetch(`/api/incidents/${id}/on-site`, { method: 'POST', body });
  },

  releaseIncident: (id) => apiPost(`/api/incidents/${id}/release`),

  resolveIncident: (id, data) => apiPost(`/api/incidents/${id}/resolve`, data),
};
