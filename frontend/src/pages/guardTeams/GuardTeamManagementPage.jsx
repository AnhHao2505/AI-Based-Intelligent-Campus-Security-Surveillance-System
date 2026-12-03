import React, { useState, useEffect, useMemo, useCallback, useRef } from 'react';
import {
  Calendar,
  ChevronLeft,
  ChevronRight,
  Plus,
  Wand2,
  Clock,
  Trash2,
  Edit2,
  Users,
  Shield,
  X,
  Sun,
  Sunset,
  Moon,
  Search,
  RefreshCw,
  Building2,
  AlertCircle,
  ClipboardList,
  Zap,
  UserCheck,
  UserX,
  ArrowRightLeft,
  FileSpreadsheet
} from 'lucide-react';
import { guardScheduleApi } from '../../api/guardScheduleApi';
import { getUsers } from '../../services/userService';
import { getAreas } from '../../services/areaService';
import { getBuildings } from '../../services/buildingService';
import { ROLES } from '../../constants/roles';
import { ErrorState, LoadingState, Select } from '../../components/ui';
import StaffingWizardModal from '../../components/guard/StaffingWizardModal';
import ExportTimesheetModal from '../../components/guard/ExportTimesheetModal';
import GuardTeamsTab from '../../components/guard/GuardTeamsTab';
import ShiftRequestsTab from '../../components/guard/ShiftRequestsTab';
import AbsenceAdjustmentTab from '../../components/guard/AbsenceAdjustmentTab';
import ConfirmPresenceModal from '../../components/guard/ConfirmPresenceModal';
import '../../styles/GuardSchedulePage.css';

// Shift Type definitions
const SHIFT_TYPES = {
  SHIFT_MORNING: {
    label: 'Ca Sáng',
    time: '06:00 - 14:00',
    startTime: '06:00',
    endTime: '14:00',
    icon: Sun,
    cssClass: 'shift-morning'
  },
  SHIFT_AFTERNOON: {
    label: 'Ca Chiều',
    time: '14:00 - 22:00',
    startTime: '14:00',
    endTime: '22:00',
    icon: Sunset,
    cssClass: 'shift-afternoon'
  },
  SHIFT_NIGHT: {
    label: 'Ca Đêm',
    time: '22:00 - 06:00',
    startTime: '22:00',
    endTime: '06:00',
    icon: Moon,
    cssClass: 'shift-night'
  }
};

// Helper to format Date to YYYY-MM-DD in local time (prevents UTC offset issues)
const formatLocalDate = (date) => {
  if (!date) return '';
  const d = new Date(date);
  const year = d.getFullYear();
  const month = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return `${year}-${month}-${day}`;
};

const isShiftSlotStartPast = (dateStr, shiftType, now = new Date()) => {
  if (!dateStr) return false;
  const [y, m, d] = dateStr.split('-').map(Number);
  const cfg = SHIFT_TYPES[shiftType] || SHIFT_TYPES.SHIFT_MORNING;
  const [sh, sm] = cfg.startTime.split(':').map(Number);
  if (![y, m, d, sh, sm].every(Number.isFinite)) return false;
  const shiftStart = new Date(y, m - 1, d, sh, sm, 0, 0);
  return now.getTime() >= shiftStart.getTime();
};

const getFirstAvailableShiftType = (dateStr, now = new Date()) => {
  const order = ['SHIFT_MORNING', 'SHIFT_AFTERNOON', 'SHIFT_NIGHT'];
  return order.find((type) => !isShiftSlotStartPast(dateStr, type, now)) || null;
};

export default function GuardTeamManagementPage() {
  // Navigation Tabs: 'SCHEDULE' | 'TEAMS' | 'REQUESTS'
  const [activeTab, setActiveTab] = useState('SCHEDULE');

  const [currentDate, setCurrentDate] = useState(new Date());
  const [selectedBuilding, setSelectedBuilding] = useState('ALL');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [buildings, setBuildings] = useState([]);

  const [guards, setGuards] = useState([]);
  const [areas, setAreas] = useState([]);
  const [shifts, setShifts] = useState([]);
  const [teams, setTeams] = useState([]);
  const [dispatches, setDispatches] = useState([]);
  const [selectedTeam, setSelectedTeam] = useState('ALL');
  const [shiftRequests, setShiftRequests] = useState([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState(null);
  const hasInitializedTeamRef = useRef(false);

  // Modals
  const [showShiftModal, setShowShiftModal] = useState(false);
  const [showWizardModal, setShowWizardModal] = useState(false);
  const [editingShift, setEditingShift] = useState(null);
  // Shift modal state for guard & home building
  const [shiftModalGuardId, setShiftModalGuardId] = useState('');
  const [shiftModalDate, setShiftModalDate] = useState('');
  const [shiftModalType, setShiftModalType] = useState('SHIFT_MORNING');
  const [shiftModalError, setShiftModalError] = useState(null);
  const [isCreateTeamModalOpen, setIsCreateTeamModalOpen] = useState(false);
  const [showBulkClearModal, setShowBulkClearModal] = useState(false);
  const [bulkClearScope, setBulkClearScope] = useState('ALL');
  const [bulkClearSelectedTeamId, setBulkClearSelectedTeamId] = useState('');
  const [clearingShifts, setClearingShifts] = useState(false);
  const [showExportModal, setShowExportModal] = useState(false);
  // V154: số ca VẮNG MẶT hôm nay FM còn chuyển được sang Đang trực (badge nút Vắng mặt trên Lịch Trực Tuần)
  const [absenceActionableCount, setAbsenceActionableCount] = useState(0);
  const [showAbsenceDrawer, setShowAbsenceDrawer] = useState(false);
  const [confirmPresenceItem, setConfirmPresenceItem] = useState(null);
  const [presenceToast, setPresenceToast] = useState('');

  // Calculate Monday to Sunday of the active week in local time
  const weekDays = useMemo(() => {
    const curr = new Date(currentDate);
    const day = curr.getDay(); // 0 is Sun, 1 is Mon
    const diffToMonday = curr.getDate() - (day === 0 ? 6 : day - 1);
    const monday = new Date(curr);
    monday.setDate(diffToMonday);
    monday.setHours(0, 0, 0, 0);

    const days = [];
    for (let i = 0; i < 7; i++) {
      const d = new Date(monday);
      d.setDate(monday.getDate() + i);
      days.push(d);
    }
    return days;
  }, [currentDate]);

  const startDateStr = formatLocalDate(weekDays[0]);
  const endDateStr = formatLocalDate(weekDays[6]);
  const todayStr = formatLocalDate(new Date());

  // Fetch all schedule data
  const fetchData = useCallback(async () => {
    setLoading(true);
    setError(null);
    // Ghi lại phần nào tải lỗi để báo cho người dùng, không im lặng hiện lịch trống
    const failedParts = [];

    // 1. Fetch guard teams & active dispatches for the week
    let teamList = [];
    try {
      const teamsRes = await guardScheduleApi.getTeams();
      teamList = Array.isArray(teamsRes) ? teamsRes : [];
      setTeams(teamList);
      if (!hasInitializedTeamRef.current && teamList.length > 0) {
        hasInitializedTeamRef.current = true;
        setSelectedTeam(teamList[0].id);
        if (teamList[0].description && teamList[0].description !== 'CO_SO_HCM') {
          setSelectedBuilding(teamList[0].description);
        }
      }
    } catch (e) {
      console.warn('Lỗi tải danh sách đội bảo vệ:', e);
      failedParts.push('đội bảo vệ');
    }

    let dispatchList = [];
    try {
      const dispatchesRes = await guardScheduleApi.getDispatches({
        startDate: startDateStr,
        endDate: endDateStr
      });
      dispatchList = Array.isArray(dispatchesRes) ? dispatchesRes : [];
      setDispatches(dispatchList);
    } catch (e) {
      console.warn('Lỗi tải danh sách điều động tăng cường:', e);
      failedParts.push('điều động tăng cường');
    }

    const guardTeamMap = new Map();
    teamList.forEach((t) => {
      (t.members || []).forEach((m) => {
        guardTeamMap.set(m.id, {
          id: t.id,
          teamName: t.teamName,
          colorCode: t.colorCode,
          buildingId: t.buildingId,
          buildingName: t.buildingName || t.description
        });
      });
    });

    const activeDispatches = dispatchList.filter((d) => d.status === 'ACTIVE');

    // 2. Fetch system users and extract active guards with team information
    try {
      const usersRes = await getUsers({ accountType: 'SYSTEM', isActive: true, size: 100 });
      const pageObj = usersRes?.users || usersRes;
      const allUsers = Array.isArray(pageObj?.content)
        ? pageObj.content
        : Array.isArray(usersRes?.content)
        ? usersRes.content
        : Array.isArray(usersRes)
        ? usersRes
        : [];

      let guardList = allUsers
        .filter(
          (u) =>
            u.isActive !== false &&
            (u.role === ROLES.GUARD ||
             u.role === 'GUARD' ||
             u.role === 'INTERNAL_GUARD' ||
             u.role === 'OUTSOURCED_GUARD')
        )
        .map((u) => {
          const teamInfo = guardTeamMap.get(u.id);
          const activeTeam = teamInfo || (u.teamId && teamList.find((t) => t.id === u.teamId)) || null;
          const teamId = activeTeam?.id || null;
          const teamName = activeTeam?.teamName || null;
          const teamBuildingId = activeTeam?.buildingId || null;
          const teamBuildingName = activeTeam?.buildingName || activeTeam?.description || null;
          const activeDisp = activeDispatches.find((d) => d.guardId === u.id);
          return {
            ...u,
            teamId,
            teamName,
            team: activeTeam ? {
              id: teamId,
              teamName,
              colorCode: activeTeam.colorCode,
              buildingId: teamBuildingId,
              buildingName: teamBuildingName
            } : null,
            activeDispatch: activeDisp ? {
              id: activeDisp.id,
              toTeamId: activeDisp.toTeamId,
              toTeamName: activeDisp.toTeamName,
              fromTeamId: activeDisp.fromTeamId,
              fromTeamName: activeDisp.fromTeamName,
              startDate: activeDisp.startDate,
              endDate: activeDisp.endDate,
              shiftType: activeDisp.shiftType,
              reason: activeDisp.reason
            } : null
          };
        });
      guardList.sort((a, b) => {
        const codeA = (a.userCode || '').trim();
        const codeB = (b.userCode || '').trim();
        if (codeA && codeB) {
          const cmp = codeA.localeCompare(codeB, undefined, { numeric: true, sensitivity: 'base' });
          if (cmp !== 0) return cmp;
        } else if (codeA) return -1;
        else if (codeB) return 1;
        return (a.fullName || '').localeCompare(b.fullName || '', 'vi', { sensitivity: 'base' });
      });
      setGuards(guardList);
    } catch (e) {
      console.warn('Lỗi tải danh sách nhân viên bảo vệ:', e);
      failedParts.push('nhân viên bảo vệ');
    }

    // 3. Fetch areas & buildings
    try {
      const [areasRes, buildingsRes] = await Promise.all([
        getAreas({ size: 100 }),
        getBuildings().catch(() => [])
      ]);

      const areaList = Array.isArray(areasRes?.content)
        ? areasRes.content
        : Array.isArray(areasRes?.areas)
        ? areasRes.areas
        : Array.isArray(areasRes)
        ? areasRes
        : [];
      setAreas(areaList);
      setBuildings(Array.isArray(buildingsRes) ? buildingsRes : []);
    } catch (e) {
      console.warn('Lỗi tải khu vực / tòa nhà:', e);
      failedParts.push('khu vực / tòa nhà');
    }

    // 4. Fetch shifts for this week
    try {
      const shiftsRes = await guardScheduleApi.getShifts({
        startDate: startDateStr,
        endDate: endDateStr,
        building: selectedBuilding === 'ALL' ? undefined : selectedBuilding
      });
      const parsedShifts = Array.isArray(shiftsRes) ? shiftsRes : shiftsRes?.content || [];
      setShifts(parsedShifts);
    } catch (e) {
      console.warn('Lỗi tải ca trực tuần:', e);
      failedParts.push('ca trực tuần');
    }

    // 5. Fetch shift requests
    try {
      const requestsRes = await guardScheduleApi.getShiftRequests();
      setShiftRequests(Array.isArray(requestsRes) ? requestsRes : []);
    } catch (e) {
      console.warn('Lỗi tải yêu cầu ca trực:', e);
      failedParts.push('yêu cầu ca trực');
    }

    if (failedParts.length > 0) {
      setError(`Không tải được: ${failedParts.join(', ')}. Dữ liệu hiển thị có thể chưa đầy đủ.`);
    }
    setLoading(false);
  }, [startDateStr, endDateStr, selectedBuilding]);

  useEffect(() => {
    fetchData();
  }, [fetchData]);

  const refreshAbsenceCount = useCallback(async () => {
    try {
      const list = await guardScheduleApi.getAbsences({ date: formatLocalDate(new Date()) });
      setAbsenceActionableCount(Array.isArray(list) ? list.filter((a) => a.canConfirm).length : 0);
    } catch (e) {
      console.warn('Lỗi tải số ca vắng mặt:', e);
    }
  }, []);

  useEffect(() => {
    refreshAbsenceCount();
  }, [refreshAbsenceCount]);

  useEffect(() => {
    if (!showAbsenceDrawer) return undefined;
    const onKeyDown = (e) => {
      if (e.key === 'Escape' && !confirmPresenceItem && !document.querySelector('[aria-labelledby="confirm-presence-title"]')) {
        setShowAbsenceDrawer(false);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [showAbsenceDrawer, confirmPresenceItem]);

  // Week navigation handlers
  const handlePrevWeek = () => {
    const prev = new Date(currentDate);
    prev.setDate(prev.getDate() - 7);
    setCurrentDate(prev);
  };

  const handleNextWeek = () => {
    const next = new Date(currentDate);
    next.setDate(next.getDate() + 7);
    setCurrentDate(next);
  };

  const handleToday = () => {
    setCurrentDate(new Date());
  };

  // Date picker handler to jump directly to any selected week
  const datePickerInputRef = useRef(null);

  const handleOpenDatePicker = () => {
    if (datePickerInputRef.current) {
      if (typeof datePickerInputRef.current.showPicker === 'function') {
        datePickerInputRef.current.showPicker();
      } else {
        datePickerInputRef.current.focus();
        datePickerInputRef.current.click();
      }
    }
  };

  const handleDatePicked = (e) => {
    const val = e.target.value;
    if (val) {
      const [year, month, day] = val.split('-').map(Number);
      const pickedDate = new Date(year, month - 1, day);
      setCurrentDate(pickedDate);
    }
  };

  // Helper to determine which building a shift belongs to
  const getShiftBuilding = useCallback((shift) => {
    if (shift.buildingName) return shift.buildingName;
    if (shift.building) return shift.building;
    // Fallback: lookup guard's team building
    const guard = guards.find((g) => g.id === (shift.guardId || shift.guard?.id));
    const guardTeamId = guard?.team?.id || guard?.teamId;
    if (guardTeamId) {
      const team = teams.find((t) => t.id === guardTeamId);
      if (team?.buildingName) return team.buildingName;
      if (team?.description) return team.description;
    }
    return null;
  }, [guards, teams]);

  // Shifts filtered for current building view (loại bỏ các ca đã hủy / đã nghỉ)
  const displayShifts = useMemo(() => {
    const activeShifts = (shifts || []).filter((s) => s.status !== 'CANCELLED');
    if (selectedBuilding === 'ALL') return activeShifts;
    return activeShifts.filter((s) => {
      const bld = getShiftBuilding(s);
      return bld === selectedBuilding;
    });
  }, [shifts, selectedBuilding, getShiftBuilding]);

  // Get short friendly building name for badges
  const getShortBuildingName = useCallback((bld) => {
    if (!bld) return null;
    const b = (buildings || []).find((item) => item.name === bld || item.id === bld);
    const name = b?.name || bld;
    if (name.includes(' - ')) {
      return name.split(' - ')[0].trim();
    }
    return name;
  }, [buildings]);

  // Full building name for tooltip / title
  const getFullBuildingName = useCallback((bld) => {
    if (!bld) return null;
    const b = (buildings || []).find((item) => item.name === bld || item.id === bld);
    return b?.name || bld;
  }, [buildings]);

  // Determine the assigned building code for a guard (only from assigned team or active dispatch)
  const getGuardAssignedBuildingCode = useCallback((guard) => {
    const guardTeamId = guard.team?.id || guard.teamId;
    const team = (teams || []).find((t) => t.id === guardTeamId);
    if (team?.buildingName) {
      return team.buildingName;
    }
    if (team?.description && team.description !== 'CO_SO_HCM') {
      return team.description;
    }
    if (guard.activeDispatch?.toTeamId) {
      const dispTeam = (teams || []).find((t) => t.id === guard.activeDispatch.toTeamId);
      if (dispTeam?.buildingName) return dispTeam.buildingName;
      if (dispTeam?.description && dispTeam.description !== 'CO_SO_HCM') return dispTeam.description;
    }
    return null;
  }, [teams]);

  const isShiftPastEndTime = useCallback((shift) => {
    if (!shift?.shiftDate || !shift?.startTime || !shift?.endTime) return false;
    const [y, m, d] = shift.shiftDate.split('-').map(Number);
    const [sh, sm] = shift.startTime.slice(0, 5).split(':').map(Number);
    const [eh, em] = shift.endTime.slice(0, 5).split(':').map(Number);
    if (![y, m, d, sh, sm, eh, em].every(Number.isFinite)) return false;
    const endDt = new Date(y, m - 1, d, eh, em, 0, 0);
    if (eh < sh || (eh === sh && em <= sm)) {
      endDt.setDate(endDt.getDate() + 1);
    }
    return Date.now() > endDt.getTime();
  }, []);

  // Delete shift handler
  const handleDeleteShift = async (id) => {
    if (!window.confirm('Bạn có chắc chắn muốn xóa ca trực này?')) return;
    try {
      await guardScheduleApi.deleteShift(id);
      fetchData();
    } catch (err) {
      alert(err.message || 'Lỗi khi xóa ca trực');
    }
  };

  // Sync shift modal state when opening or switching editingShift
  useEffect(() => {
    if (showShiftModal) {
      const gId = editingShift?.guardId || editingShift?.guard?.id || '';
      const initialDate = editingShift?.shiftDate || formatLocalDate(new Date());
      const initialType = editingShift?.id
        ? (editingShift.shiftType || 'SHIFT_MORNING')
        : (editingShift?.shiftType && !isShiftSlotStartPast(initialDate, editingShift.shiftType)
            ? editingShift.shiftType
            : (getFirstAvailableShiftType(initialDate) || 'SHIFT_MORNING'));
      setShiftModalGuardId(gId);
      setShiftModalDate(initialDate);
      setShiftModalType(initialType);
      setShiftModalError(null);
    } else {
      setShiftModalGuardId('');
      setShiftModalDate('');
      setShiftModalType('SHIFT_MORNING');
      setShiftModalError(null);
    }
  }, [showShiftModal, editingShift]);

  const selectedShiftGuard = useMemo(() => {
    return guards.find((g) => g.id === shiftModalGuardId) || null;
  }, [guards, shiftModalGuardId]);

  const guardHomeTeam = useMemo(() => {
    if (!selectedShiftGuard) return null;
    const teamId = selectedShiftGuard.team?.id || selectedShiftGuard.teamId;
    if (!teamId) return null;
    return teams.find((t) => t.id === teamId) || null;
  }, [selectedShiftGuard, teams]);

  const guardHomeBuilding = useMemo(() => {
    if (!guardHomeTeam) return null;
    if (guardHomeTeam.buildingId) {
      const found = buildings.find((b) => b.id === guardHomeTeam.buildingId);
      if (found) return found;
    }
    if (guardHomeTeam.buildingName) {
      const found = buildings.find((b) => b.name === guardHomeTeam.buildingName);
      if (found) return found;
    }
    if (guardHomeTeam.description && guardHomeTeam.description !== 'CO_SO_HCM') {
      const found = buildings.find((b) => b.name === guardHomeTeam.description || b.id === guardHomeTeam.description);
      if (found) return found;
    }
    return null;
  }, [guardHomeTeam, buildings]);

  const guardHomeBuildingName = useMemo(() => {
    return guardHomeBuilding?.name || guardHomeTeam?.buildingName || (guardHomeTeam?.description !== 'CO_SO_HCM' ? guardHomeTeam?.description : null) || 'Chưa gán toà';
  }, [guardHomeBuilding, guardHomeTeam]);

  const pendingRequestsCount = useMemo(() => {
    return shiftRequests.filter((r) => r.status === 'PENDING').length;
  }, [shiftRequests]);

  // Set of guard IDs having shifts in current view
  const guardIdsWithShiftsThisWeek = useMemo(() => {
    const set = new Set();
    displayShifts.forEach((s) => {
      if (s.guard?.id) set.add(s.guard.id);
      if (s.guardId) set.add(s.guardId);
    });
    return set;
  }, [displayShifts]);

  // Teams that have active shifts or belong to the currently selected building
  const activeTeamsForBuilding = useMemo(() => {
    if (selectedBuilding === 'ALL') return [];

    const guardTeamMap = new Map();
    guards.forEach((g) => {
      const tid = g.team?.id || g.teamId;
      if (tid) guardTeamMap.set(g.id, tid);
    });

    const teamShiftCounts = new Map();
    displayShifts.forEach((s) => {
      const gid = s.guard?.id || s.guardId;
      const tid = guardTeamMap.get(gid);
      if (tid) {
        teamShiftCounts.set(tid, (teamShiftCounts.get(tid) || 0) + 1);
      }
    });

    return teams
      .map((t) => ({
        team: t,
        shiftCount: teamShiftCounts.get(t.id) || 0,
        isAssignedToBuilding: t.description === selectedBuilding
      }))
      .filter((item) => item.shiftCount > 0 || item.isAssignedToBuilding)
      .sort((a, b) => b.shiftCount - a.shiftCount);
  }, [selectedBuilding, displayShifts, guards, teams]);

  // Map of teamId -> shiftCount for dropdown labels
  const teamShiftCountsMap = useMemo(() => {
    if (selectedBuilding === 'ALL') return new Map();
    const map = new Map();
    activeTeamsForBuilding.forEach(({ team, shiftCount }) => {
      map.set(team.id, shiftCount);
    });
    return map;
  }, [selectedBuilding, activeTeamsForBuilding]);

  // Filtered guards by team, building, search and hideEmptyGuards
  const filteredGuards = useMemo(() => {
    let result = guards;

    // 1. Filter by Building
    if (selectedBuilding !== 'ALL') {
      const buildingTeamIds = new Set(
        teams.filter((t) => t.description === selectedBuilding).map((t) => t.id)
      );

      result = result.filter((g) => {
        const guardTeamId = g.team?.id || g.teamId;
        const belongsToBuildingTeam = guardTeamId && buildingTeamIds.has(guardTeamId);
        const hasShiftsAtBuilding = guardIdsWithShiftsThisWeek.has(g.id);
        const dispatchedToBuilding =
          (g.activeDispatch && buildingTeamIds.has(g.activeDispatch.toTeamId)) ||
          dispatches.some((d) => d.guardId === g.id && buildingTeamIds.has(d.toTeamId) && d.status === 'ACTIVE');

        return belongsToBuildingTeam || hasShiftsAtBuilding || dispatchedToBuilding;
      });
    }

    // 2. Filter by Team
    if (selectedTeam !== 'ALL') {
      const foundTeam = (teams || []).find((t) => t.id === selectedTeam);
      const teamMemberIds = (foundTeam?.members && foundTeam.members.length > 0)
        ? new Set(foundTeam.members.map((m) => m.id))
        : null;
      result = result.filter(
        (g) =>
          g.team?.id === selectedTeam ||
          g.teamId === selectedTeam ||
          (teamMemberIds && teamMemberIds.has(g.id)) ||
          (g.activeDispatch && g.activeDispatch.toTeamId === selectedTeam) ||
          dispatches.some((d) => d.guardId === g.id && d.toTeamId === selectedTeam && d.status === 'ACTIVE')
      );
    }

    // 3. Keyword search
    if (searchKeyword.trim()) {
      const kw = searchKeyword.toLowerCase().trim();
      result = result.filter(
        (g) =>
          (g.fullName && g.fullName.toLowerCase().includes(kw)) ||
          (g.userCode && g.userCode.toLowerCase().includes(kw)) ||
          (g.email && g.email.toLowerCase().includes(kw))
      );
    }
    return result;
  }, [guards, selectedTeam, selectedBuilding, teams, searchKeyword, dispatches]);

  // Group guards into official members vs dispatched members
  const { officialMembers, dispatchedMembers } = useMemo(() => {
    if (selectedTeam === 'ALL') {
      return { officialMembers: filteredGuards, dispatchedMembers: [] };
    }
    const official = [];
    const dispatched = [];
    filteredGuards.forEach((g) => {
      const isDispatched =
        (g.activeDispatch && g.activeDispatch.toTeamId === selectedTeam && g.teamId !== selectedTeam) ||
        dispatches.some((d) => d.guardId === g.id && d.toTeamId === selectedTeam && d.status === 'ACTIVE' && g.teamId !== selectedTeam);

      if (isDispatched) {
        dispatched.push(g);
      } else {
        official.push(g);
      }
    });
    return { officialMembers: official, dispatchedMembers: dispatched };
  }, [filteredGuards, selectedTeam, dispatches]);

  const officialShiftsCount = useMemo(() => {
    const ids = new Set(officialMembers.map((g) => g.id));
    return displayShifts.filter((s) => ids.has(s.guardId) || ids.has(s.guard?.id)).length;
  }, [officialMembers, displayShifts]);

  const dispatchedShiftsCount = useMemo(() => {
    const ids = new Set(dispatchedMembers.map((g) => g.id));
    return displayShifts.filter((s) => ids.has(s.guardId) || ids.has(s.guard?.id)).length;
  }, [dispatchedMembers, displayShifts]);

  // Handle team filter change
  const handleTeamChange = (teamId) => {
    setSelectedTeam(teamId);
    if (teamId !== 'ALL') {
      const team = teams.find((t) => t.id === teamId);
      if (team?.description && team.description !== 'CO_SO_HCM') {
        setSelectedBuilding(team.description);
      } else {
        setSelectedBuilding('ALL');
      }
    } else {
      setSelectedBuilding('ALL');
    }
  };

  // KPI Calculations
  const totalGuardsCount = filteredGuards.length;
  const totalShiftsCount = displayShifts.length;
  const todayShifts = useMemo(() => displayShifts.filter((s) => s.shiftDate === todayStr), [displayShifts, todayStr]);
  const todayMorningCount = todayShifts.filter((s) => s.shiftType === 'SHIFT_MORNING').length;
  const todayAfternoonCount = todayShifts.filter((s) => s.shiftType === 'SHIFT_AFTERNOON').length;
  const todayNightCount = todayShifts.filter((s) => s.shiftType === 'SHIFT_NIGHT').length;



  // Open Bulk Clear Modal
  const handleOpenBulkClear = () => {
    if (selectedTeam !== 'ALL') {
      setBulkClearScope('TEAM');
      setBulkClearSelectedTeamId(selectedTeam);
    } else {
      setBulkClearScope('ALL');
      setBulkClearSelectedTeamId(teams.length > 0 ? teams[0].id : '');
    }
    setShowBulkClearModal(true);
  };

  // Target shifts count for bulk clear preview
  const bulkClearTargetShiftsCount = useMemo(() => {
    const scheduledShifts = displayShifts.filter((s) => s.status === 'SCHEDULED');
    if (bulkClearScope === 'ALL') {
      return scheduledShifts.length;
    }
    if (bulkClearScope === 'TEAM' && bulkClearSelectedTeamId) {
      const foundTeam = teams.find((t) => t.id === bulkClearSelectedTeamId);
      const memberIds = new Set((foundTeam?.members || []).map((m) => m.id));
      const teamDispatches = dispatches.filter((d) => d.toTeamId === bulkClearSelectedTeamId && d.status === 'ACTIVE');
      teamDispatches.forEach((d) => memberIds.add(d.guardId));

      return scheduledShifts.filter((s) => memberIds.has(s.guardId) || memberIds.has(s.guard?.id)).length;
    }
    return scheduledShifts.length;
  }, [shifts, bulkClearScope, bulkClearSelectedTeamId, teams, dispatches]);

  // Execute Bulk Clear
  const handleExecuteBulkClear = async () => {
    setClearingShifts(true);
    try {
      const targetTeamId = bulkClearScope === 'TEAM' ? bulkClearSelectedTeamId : undefined;
      const res = await guardScheduleApi.bulkClearShifts({
        startDate: startDateStr,
        endDate: endDateStr,
        teamId: targetTeamId || undefined,
        building: selectedBuilding === 'ALL' ? undefined : selectedBuilding,
        onlyScheduled: true
      });
      await fetchData();
      setShowBulkClearModal(false);
      alert(res?.message || `Đã xóa thành công ${res?.clearedCount || 0} ca trực!`);
    } catch (err) {
      alert(err.message || 'Lỗi khi xóa lịch trực');
    } finally {
      setClearingShifts(false);
    }
  };

  // Render an individual guard row in the matrix table
  // Render an individual guard row in the matrix table
  const renderGuardRow = (guard) => {
    const bldCode = getGuardAssignedBuildingCode(guard);
    const bldShort = getShortBuildingName(bldCode);
    const bldFull = getFullBuildingName(bldCode);

    return (
      <tr key={guard.id}>
        {/* Guard Info Cell */}
        <td className="matrix-td-info">
          <div className="flex flex-col justify-center min-w-0 py-0.5">
            <div
              className="font-bold text-slate-900 dark:text-slate-100 text-sm leading-snug truncate"
              title={guard.fullName}
            >
              {guard.fullName || 'Nhân viên bảo vệ'}
            </div>
            <div className="mt-1.5 flex items-center gap-1.5 flex-wrap">
              {/* Mã NV */}
              <span className="inline-flex items-center font-mono font-semibold bg-slate-100 dark:bg-slate-800 text-slate-700 dark:text-slate-300 border border-slate-200 dark:border-slate-700 px-2 py-0.5 rounded text-[11px] whitespace-nowrap shadow-xs">
                {guard.userCode || 'NV-BV'}
              </span>

              {/* Khi đang xem tất cả các đội (selectedTeam === 'ALL'): hiển thị badge Đội */}
              {selectedTeam === 'ALL' && (
                (guard.teamName || guard.team?.teamName) ? (
                  <span
                    className="inline-flex items-center px-1.5 py-0.5 rounded text-[10px] font-semibold truncate max-w-[120px]"
                    style={{
                      backgroundColor: guard.team?.colorCode ? `${guard.team.colorCode}18` : '#eff6ff',
                      color: guard.team?.colorCode || '#2563eb',
                      border: `1px solid ${guard.team?.colorCode ? `${guard.team.colorCode}40` : '#bfdbfe'}`
                    }}
                    title={`Đội: ${guard.teamName || guard.team?.teamName}`}
                  >
                    {guard.teamName || guard.team?.teamName}
                  </span>
                ) : (
                  <span className="text-[10px] text-slate-400 font-medium">
                    Chưa phân đội
                  </span>
                )
              )}

              {/* Tòa nhà / Khuôn viên đang được gán */}
              {bldShort ? (
                <span
                  className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded text-[10px] font-semibold bg-blue-50 dark:bg-blue-950/40 text-blue-700 dark:text-blue-300 border border-blue-200 dark:border-blue-800/60 shadow-xs"
                  title={`Cơ sở phụ trách: ${bldFull}`}
                >
                  <Building2 size={11} className="text-blue-600 dark:text-blue-400 shrink-0" />
                  <span className="truncate max-w-[130px]">{bldShort}</span>
                </span>
              ) : (
                <span className="text-[10px] text-slate-400 font-medium italic">
                  Chưa gán tòa
                </span>
              )}

              {/* Badge điều động tăng cường (nếu có) */}
              {guard.activeDispatch && (
                <span
                  className="inline-flex items-center gap-1 px-1.5 py-0.5 rounded text-[10px] font-bold bg-amber-50 dark:bg-amber-950/40 text-amber-700 dark:text-amber-300 border border-amber-300 dark:border-amber-700/60 shadow-xs"
                  title={`Điều động: ${guard.activeDispatch.toTeamName} (${guard.activeDispatch.startDate} ~ ${guard.activeDispatch.endDate})${guard.activeDispatch.reason ? ' · ' + guard.activeDispatch.reason : ''}`}
                >
                  <Zap size={10} className="shrink-0 text-amber-600 dark:text-amber-400" />
                  <span>
                    {selectedTeam === guard.activeDispatch.toTeamId
                      ? `Từ ${guard.teamName || guard.team?.teamName || 'đội khác'}`
                      : guard.activeDispatch.toTeamName}
                  </span>
                  {guard.activeDispatch.shiftType && (
                    <span className="font-normal opacity-85">
                      ({guard.activeDispatch.shiftType === 'SHIFT_MORNING' ? 'Sáng' : guard.activeDispatch.shiftType === 'SHIFT_AFTERNOON' ? 'Chiều' : 'Đêm'})
                    </span>
                  )}
                </span>
              )}
            </div>
          </div>
        </td>

      {/* 7 Day Slot Cells */}
      {weekDays.map((d, i) => {
        const dateStr = formatLocalDate(d);
        const guardDayShifts = displayShifts.filter(
          (s) => (s.guardId === guard.id || s.guard?.id === guard.id) && s.shiftDate === dateStr
        );
        const isToday = dateStr === todayStr;



        return (
          <td
            key={i}
            className={`matrix-td-slot ${isToday ? 'is-today' : ''}`}
          >
            <div className="flex flex-col gap-2 min-h-[96px]">
              {guardDayShifts.map((shift) => {
                const shiftConfig = SHIFT_TYPES[shift.shiftType] || SHIFT_TYPES.SHIFT_MORNING;
                const Icon = shiftConfig.icon;
                const isDispatched = shift.notes && shift.notes.includes('⚡');
                const isSubstitute = shift.notes && (shift.notes.includes('Trực thay do ') || shift.notes.includes('Trực thay'));
                const isSwap = shift.notes && (shift.notes.includes('Đổi ca: Chuyển từ ') || shift.notes.includes('Đổi ca'));

                // Parse substitute name from notes: "Trực thay do Dương Văn Long nghỉ phép"
                let substituteForName = '';
                if (isSubstitute) {
                  const match = shift.notes.match(/Trực thay do (.+?) nghỉ phép/);
                  if (match) {
                    substituteForName = match[1].trim();
                  } else {
                    substituteForName = shift.notes.replace('Trực thay do ', '').replace(' nghỉ phép', '').trim();
                  }
                }

                // Parse swap name from notes: "Đổi ca: Chuyển từ Phạm Minh Dũng sang Trần Quốc Bảo"
                let swapFromName = '';
                if (isSwap) {
                  const match = shift.notes.match(/Đổi ca: Chuyển từ (.+?) sang/);
                  if (match) {
                    swapFromName = match[1].trim();
                  }
                }

                return (
                  <div
                    key={shift.id}
                    className={`shift-card ${shiftConfig.cssClass}`}
                  >
                    {/* Top & Middle Content */}
                    <div>
                      {/* Header: Shift Title & Actions */}
                      <div className="flex items-center justify-between gap-1.5 font-bold">
                        <span className="flex items-center gap-1 whitespace-nowrap min-w-0">
                          <Icon size={13} className="shrink-0" />
                          <span className="truncate">{shiftConfig.label}</span>
                        </span>
                        <div className="flex items-center gap-0.5 shrink-0">
                          <button
                            onClick={() => {
                              setEditingShift(shift);
                              setShowShiftModal(true);
                            }}
                            className="p-1 hover:bg-black/10 rounded transition"
                            title="Chỉnh sửa ca"
                          >
                            <Edit2 size={12} />
                          </button>
                          <button
                            onClick={() => handleDeleteShift(shift.id)}
                            className="p-1 hover:bg-black/10 text-red-600 rounded transition"
                            title="Xóa ca"
                          >
                            <Trash2 size={12} />
                          </button>
                        </div>
                      </div>

                      {/* Time */}
                      <div className="flex items-center gap-1 mt-1 text-[11px] font-semibold opacity-90 whitespace-nowrap">
                        <Clock size={11} className="shrink-0" />
                        <span>
                          {(shift.startTime && shift.startTime.length >= 5 ? shift.startTime.substring(0, 5) : shift.startTime)} — {(shift.endTime && shift.endTime.length >= 5 ? shift.endTime.substring(0, 5) : shift.endTime)}
                        </span>
                      </div>

                      {/* Dispatched event note tag */}
                      {isDispatched && (
                        <div
                          className="mt-1 px-1.5 py-0.5 rounded bg-black/5 dark:bg-white/10 text-[10.5px] font-medium flex items-center gap-1 opacity-90"
                          title={shift.notes}
                        >
                          <Zap size={11} className="shrink-0 opacity-80" />
                          <span className="truncate">
                            {shift.notes.replace('⚡ Điều động tăng cường: ', '').replace('⚡ Điều động tăng cường', 'Tăng cường sự kiện')}
                          </span>
                        </div>
                      )}

                      {/* Substitute note tag */}
                      {isSubstitute && (
                        <div
                          className="mt-1 px-1.5 py-0.5 rounded bg-black/5 dark:bg-white/10 text-[10.5px] font-medium flex items-center gap-1 opacity-90"
                          title={shift.notes}
                        >
                          <UserCheck size={11} className="shrink-0 opacity-80" />
                          <span className="truncate">
                            Trực thay: <strong className="font-semibold">{substituteForName || 'Đồng nghiệp'}</strong>
                          </span>
                        </div>
                      )}

                      {/* Swap note tag */}
                      {isSwap && (
                        <div
                          className="mt-1 px-1.5 py-0.5 rounded bg-black/5 dark:bg-white/10 text-[10.5px] font-medium flex items-center gap-1 opacity-90"
                          title={shift.notes}
                        >
                          <ArrowRightLeft size={11} className="shrink-0 opacity-80" />
                          <span className="truncate">
                            Đổi từ: <strong className="font-semibold">{swapFromName || 'Đồng nghiệp'}</strong>
                          </span>
                        </div>
                      )}
                    </div>

                    {/* Status badge */}
                    <div className="mt-1.5 pt-1 border-t border-black/10 dark:border-white/10 flex items-center justify-between text-[10px]">
                      {shift.status === 'CHECKED_IN' ? (
                        isShiftPastEndTime(shift) ? (
                          <span className="text-amber-700 dark:text-amber-300 font-bold flex items-center gap-1">
                            Quá giờ · Chưa check-out
                          </span>
                        ) : (
                          <span className="text-emerald-700 dark:text-emerald-300 font-bold flex items-center gap-1">
                            <span className="live-pulse" /> Đang nhận ca
                          </span>
                        )
                      ) : shift.status === 'COMPLETED' ? (
                        <span className="opacity-80 font-medium">Đã hoàn thành</span>
                      ) : shift.status === 'ABSENT' ? (
                        <span className="text-rose-600 dark:text-rose-400 font-bold">Vắng mặt</span>
                      ) : shift.status === 'CANCELLED' ? (
                        <span className="text-slate-500 font-medium line-through">Đã hủy</span>
                      ) : (
                        <span className="opacity-75">Đã lên lịch</span>
                      )}

                      {shift.isOvertime && (
                        <span className="px-1.5 py-0.5 rounded text-[9px] font-bold bg-amber-200 dark:bg-amber-900/70 text-amber-900 dark:text-amber-200 shrink-0">
                          OT
                        </span>
                      )}
                    </div>

                    {shift.status === 'ABSENT' &&
                      !isShiftPastEndTime(shift) &&
                      guard.isActive !== false &&
                      guard.status !== 'INACTIVE' && (
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            setConfirmPresenceItem({
                              shiftId: shift.id,
                              guardName: guard.fullName || shift.guardName || 'Bảo vệ',
                              guardCode: guard.userCode || shift.guardCode || '',
                              teamName: guard.teamName || guard.team?.teamName || shift.teamName || '',
                              shiftType: shift.shiftType,
                              shiftDate: shift.shiftDate,
                              startTime: shift.startTime,
                              endTime: shift.endTime,
                            });
                          }}
                          className="mt-1.5 w-full inline-flex items-center justify-center gap-1 px-2 py-1 rounded-md text-[10.5px] font-semibold bg-emerald-50 hover:bg-emerald-100 text-emerald-700 border border-emerald-200 dark:bg-emerald-950/60 dark:hover:bg-emerald-900/70 dark:text-emerald-300 dark:border-emerald-800/70 transition cursor-pointer"
                          title="Xác nhận bảo vệ đã có mặt và chuyển ca sang Đang trực"
                        >
                          <UserCheck size={11} className="shrink-0" />
                          <span>Xác nhận có mặt</span>
                        </button>
                    )}
                  </div>
                );
              })}

              {/* Khi ngày này chưa có ca và còn ít nhất 1 ca chưa qua giờ: hiển thị nút Phân ca nhanh khi hover */}
              {guardDayShifts.length === 0 && (() => {
                const firstAvailableType = getFirstAvailableShiftType(dateStr);
                if (!firstAvailableType) return null;
                const firstCfg = SHIFT_TYPES[firstAvailableType];
                return (
                  <button
                    onClick={() => {
                      setEditingShift({
                        guardId: guard.id,
                        shiftDate: dateStr,
                        shiftType: firstAvailableType,
                        startTime: firstCfg.startTime,
                        endTime: firstCfg.endTime
                      });
                      setShowShiftModal(true);
                    }}
                    className="slot-quick-add-btn"
                    title="Thêm ca trực nhanh cho ngày này"
                  >
                    <Plus size={13} /> Phân ca
                  </button>
                );
              })()}
            </div>
          </td>
        );
      })}
    </tr>
    );
  };

  return (
    <div className="guard-schedule-page space-y-6">
      {error && !loading && (
        <ErrorState
          size="sm"
          title="Một phần dữ liệu không tải được"
          message={error}
          onRetry={fetchData}
        />
      )}
      {/* 1. Header & Command Bar */}
      <div className="schedule-header">
        <div className="min-w-0">
          <h1 className="schedule-header-title">
            <Calendar className="text-blue-600 dark:text-blue-400 shrink-0" />
            <span>Quản Lý Đội Bảo Vệ</span>
          </h1>
          <p className="schedule-header-subtitle">
            Lịch trực tuần, phân bổ đội và phê duyệt đổi/nghỉ ca
          </p>
        </div>

        <div className="schedule-header__actions">
          {activeTab === 'SCHEDULE' && (
            <div className="flex items-center flex-wrap gap-2 sm:gap-2.5 shrink-0">
              <button
                type="button"
                onClick={() => setShowAbsenceDrawer(true)}
                className={`schedule-btn-secondary ${
                  absenceActionableCount > 0
                    ? 'text-rose-700 dark:text-rose-300 border-rose-300 dark:border-rose-800/80 bg-rose-50/70 dark:bg-rose-950/30 hover:bg-rose-100/80 dark:hover:bg-rose-950/50'
                    : ''
                }`}
                title="Xem ca vắng mặt và lịch sử điều chỉnh"
              >
                <UserX
                  size={15}
                  className={absenceActionableCount > 0 ? 'text-rose-600 dark:text-rose-400 shrink-0' : 'shrink-0'}
                />
                <span>Vắng mặt</span>
                {absenceActionableCount > 0 && (
                  <span className="inline-flex items-center justify-center min-w-[20px] h-5 px-1.5 rounded-full text-[11px] font-bold bg-rose-600 text-white">
                    {absenceActionableCount}
                  </span>
                )}
              </button>
              <button
                type="button"
                onClick={() => setShowExportModal(true)}
                className="schedule-btn-secondary text-emerald-700 dark:text-emerald-400 border-emerald-300 dark:border-emerald-800/80 hover:bg-emerald-50 dark:hover:bg-emerald-950/40"
                title="Xuất bảng chấm công Excel"
              >
                <FileSpreadsheet size={16} className="text-emerald-600 dark:text-emerald-400 shrink-0" />
                <span>Xuất Excel</span>
              </button>
              {shifts.length > 0 && (
                <button
                  type="button"
                  onClick={handleOpenBulkClear}
                  className="schedule-btn-secondary text-rose-600 hover:text-rose-700 dark:text-rose-400 border-rose-200 dark:border-rose-900/60 hover:bg-rose-50 dark:hover:bg-rose-950/40"
                  title="Xóa các ca chưa diễn ra trong tuần"
                >
                  <Trash2 size={15} className="text-rose-500 shrink-0" />
                  <span>Xóa Lịch Tuần</span>
                </button>
              )}
              <button
                type="button"
                onClick={() => setShowWizardModal(true)}
                className="schedule-btn-primary"
              >
                <Wand2 size={16} className="shrink-0" />
                <span>Gán Lịch Trực</span>
              </button>
            </div>
          )}

          {activeTab === 'TEAMS' && (
            <button
              type="button"
              onClick={() => setIsCreateTeamModalOpen(true)}
              className="schedule-btn-primary"
            >
              <Plus size={16} strokeWidth={2.5} className="shrink-0" />
              <span>Thêm Đội Mới</span>
            </button>
          )}
        </div>
      </div>

      {/* 2. Navigation Tabs */}
      <nav className="schedule-tabs" aria-label="Phân nhóm quản lý lịch trực và đội bảo vệ">
        <button
          type="button"
          className={`schedule-tab-btn ${activeTab === 'SCHEDULE' ? 'schedule-tab-btn--active' : ''}`}
          onClick={() => setActiveTab('SCHEDULE')}
        >
          <Calendar size={17} />
          <span>Lịch Trực Tuần</span>
        </button>

        <button
          type="button"
          className={`schedule-tab-btn ${activeTab === 'TEAMS' ? 'schedule-tab-btn--active' : ''}`}
          onClick={() => setActiveTab('TEAMS')}
        >
          <Users size={17} />
          <span>Đội Bảo Vệ</span>
          <span className="schedule-tab-badge">
            {teams.length}
          </span>
        </button>

        <button
          type="button"
          className={`schedule-tab-btn ${activeTab === 'REQUESTS' ? 'schedule-tab-btn--active' : ''}`}
          onClick={() => setActiveTab('REQUESTS')}
        >
          <ClipboardList size={17} />
          <span>Yêu Cầu Đổi / Nghỉ Ca</span>
          {pendingRequestsCount > 0 && (
            <span className="schedule-tab-badge schedule-tab-badge--warning">
              {pendingRequestsCount}
            </span>
          )}
        </button>
      </nav>

      {/* 3. TAB 1: WEEKLY SCHEDULE VIEW */}
      {activeTab === 'SCHEDULE' && (
        <div className="space-y-5">
          {presenceToast && (
            <div
              role="status"
              className="flex gap-3 items-center rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-800 dark:border-emerald-900 dark:bg-emerald-950/40 dark:text-emerald-200"
            >
              <UserCheck size={18} className="shrink-0" />
              <span className="flex-1">{presenceToast}</span>
              <button
                type="button"
                onClick={() => setPresenceToast('')}
                aria-label="Đóng thông báo"
                className="schedule-modal__close-btn"
              >
                <X size={16} />
              </button>
            </div>
          )}
          {/* Readiness KPI Cards */}
          <div className="schedule-kpi-grid">
        {/* Card 1: Total Guards */}
        <div className="schedule-kpi-card">
          <div>
            <span className="text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400">
              Quân Số Bảo Vệ
            </span>
            <div className="text-2xl font-black text-slate-900 dark:text-white mt-1">
              {totalGuardsCount} <span className="text-sm font-normal text-slate-500">nhân viên</span>
            </div>
          </div>
          <div className="schedule-kpi-icon-wrap kpi-icon-blue">
            <Users size={20} />
          </div>
        </div>

        {/* Card 2: Week Shifts */}
        <div className="schedule-kpi-card">
          <div>
            <span className="text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400">
              Ca Tuần Này
            </span>
            <div className="text-2xl font-black text-slate-900 dark:text-white mt-1">
              {totalShiftsCount} <span className="text-sm font-normal text-slate-500">ca</span>
            </div>
            <p className="text-xs text-slate-500 dark:text-slate-400 mt-1">
              {weekDays[0].toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit' })} —{' '}
              {weekDays[6].toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit' })}
            </p>
          </div>
          <div className="schedule-kpi-icon-wrap kpi-icon-purple">
            <Calendar size={20} />
          </div>
        </div>

        {/* Card 3: Today Shifts Breakdown */}
        <div className="schedule-kpi-card">
          <div>
            <span className="text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400">
              Ca Hôm Nay
            </span>
            <div className="text-2xl font-black text-slate-900 dark:text-white mt-1">
              {todayShifts.length} <span className="text-sm font-normal text-slate-500">ca</span>
            </div>
            <div className="flex items-center gap-2 mt-1 text-xs font-medium text-slate-600 dark:text-slate-300">
              <span className="text-sky-600 dark:text-sky-400">{todayMorningCount} Sáng</span>
              <span>·</span>
              <span className="text-amber-600 dark:text-amber-400">{todayAfternoonCount} Chiều</span>
              <span>·</span>
              <span className="text-purple-600 dark:text-purple-400">{todayNightCount} Đêm</span>
            </div>
          </div>
          <div className="schedule-kpi-icon-wrap kpi-icon-amber">
            <Clock size={20} />
          </div>
        </div>
      </div>

      {/* 4. Toolbar: Date Navigation & View Mode Switcher */}
      <div className="schedule-toolbar flex-col gap-3">
        {/* Top Row: Week Navigator on Left, View Mode Tabs on Right */}
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 w-full">
          {/* Week Controls */}
          <div className="flex items-center gap-2">
            <div className="week-navigator">
              <button onClick={handlePrevWeek} className="week-nav-btn" title="Tuần trước">
                <ChevronLeft size={18} />
              </button>
              <button
                type="button"
                onClick={handleToday}
                className="week-today-btn"
                title="Quay về tuần hiện tại"
              >
                Hôm nay
              </button>
              <button onClick={handleNextWeek} className="week-nav-btn" title="Tuần sau">
                <ChevronRight size={18} />
              </button>
            </div>

            <div
              className="week-date-badge"
              onClick={handleOpenDatePicker}
              title="Nhấn để chọn ngày và chuyển tuần hiển thị"
              role="button"
              tabIndex={0}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  handleOpenDatePicker();
                }
              }}
            >
              <Calendar size={14} className="text-blue-600 dark:text-blue-400 shrink-0" />
              <span>
                {weekDays[0].toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit' })} —{' '}
                {weekDays[6].toLocaleDateString('vi-VN', {
                  day: '2-digit',
                  month: '2-digit',
                  year: 'numeric'
                })}
              </span>
              <input
                ref={datePickerInputRef}
                type="date"
                value={formatLocalDate(currentDate)}
                onChange={handleDatePicked}
                className="week-date-badge__native-input"
                tabIndex={-1}
                aria-hidden="true"
              />
            </div>

            <button
              onClick={fetchData}
              disabled={loading}
              className="p-2 text-slate-500 hover:text-blue-600 hover:bg-slate-100 dark:hover:bg-slate-800 rounded-lg transition"
              title="Làm mới dữ liệu"
            >
              <RefreshCw size={16} className={loading ? 'animate-spin' : ''} />
            </button>
          </div>
        </div>

        {/* Bottom Row: Team Selector, Building Selector & Search Filter */}
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pt-3 border-t border-slate-100 dark:border-slate-800/80 w-full">
          <div className="flex flex-wrap items-center gap-3">
            {/* Lọc theo Đội */}
            <div className="flex items-center gap-2">
              <Users size={16} className="text-slate-400 shrink-0" />
              <span className="text-xs font-semibold text-slate-500">Đội:</span>
              <Select
                className="ui-select-group--filter"
                value={selectedTeam}
                onChange={(e) => handleTeamChange(e.target.value)}
                options={[
                  { value: 'ALL', label: 'Tất cả đội' },
                  ...teams.map((t) => {
                    const bName = getShortBuildingName(t.description);
                    const suffix = bName ? ` (${bName})` : '';
                    return { value: t.id, label: `${t.teamName}${suffix}` };
                  }),
                ]}
              />
            </div>
          </div>

          <div className="flex items-center gap-3">
            <div className="schedule-search-box">
              <Search size={14} className="schedule-search-icon" />
              <input
                type="text"
                value={searchKeyword}
                onChange={(e) => setSearchKeyword(e.target.value)}
                placeholder="Tìm tên, mã NV, chốt..."
                className="schedule-search-input"
              />
              {searchKeyword && (
                <button
                  type="button"
                  onClick={() => setSearchKeyword('')}
                  className="schedule-search-clear"
                  title="Xóa tìm kiếm"
                >
                  <X size={13} />
                </button>
              )}
            </div>
          </div>
        </div>
      </div>

      {/* 5. GUARD MATRIX (Guards x 7 Days) */}
      <div className="schedule-matrix-wrap">
          <table className="schedule-matrix-table">
            <thead>
              <tr>
                <th className="matrix-th-guard">Nhân Viên Bảo Vệ ({filteredGuards.length})</th>
                {weekDays.map((d, i) => {
                  const dayStr = formatLocalDate(d);
                  const isToday = dayStr === todayStr;
                  const dayShiftsCount = displayShifts.filter(
                    (s) => s.shiftDate === dayStr
                  ).length;
                  return (
                    <th key={i} className={`matrix-th-day ${isToday ? 'is-today' : ''}`}>
                      <div className="text-[11px] uppercase font-bold text-slate-500 dark:text-slate-400">
                        {['Chủ nhật', 'Thứ 2', 'Thứ 3', 'Thứ 4', 'Thứ 5', 'Thứ 6', 'Thứ 7'][d.getDay()]}
                      </div>
                      <div className="text-base font-extrabold text-slate-800 dark:text-white mt-0.5">
                        {d.toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit' })}
                      </div>
                      <div className="text-[10px] font-medium text-slate-400 dark:text-slate-500 mt-0.5">
                        {dayShiftsCount} ca trực
                      </div>
                    </th>
                  );
                })}
              </tr>
            </thead>
            <tbody>
              {loading ? (
                <tr>
                  <td colSpan={8} className="py-12">
                    <LoadingState size="md" text="Đang tải dữ liệu ca trực tuần..." />
                  </td>
                </tr>
              ) : error && guards.length === 0 ? (
                <tr>
                  <td colSpan={8} className="py-12">
                    <div className="schedule-empty-card">
                      <div className="schedule-empty-icon text-rose-500">
                        <AlertCircle size={32} />
                      </div>
                      <h3 className="text-base font-bold text-slate-800 dark:text-white mb-1">
                        Không thể tải dữ liệu ca trực
                      </h3>
                      <p className="text-xs text-rose-500 dark:text-rose-400 max-w-md mb-4">
                        {error}
                      </p>
                      <button
                        onClick={fetchData}
                        className="px-4 py-2 bg-blue-600 hover:bg-blue-700 text-white rounded-lg text-xs font-bold transition flex items-center gap-2 mx-auto"
                      >
                        <RefreshCw size={14} /> Thử lại
                      </button>
                    </div>
                  </td>
                </tr>
              ) : filteredGuards.length === 0 ? (
                <tr>
                  <td colSpan={8}>
                    <div className="schedule-empty-card">
                      <div className="schedule-empty-icon">
                        <Users size={32} />
                      </div>
                      <h3 className="text-base font-bold text-slate-800 dark:text-white mb-1">
                        Không có nhân sự phù hợp
                      </h3>
                      <p className="text-xs text-slate-500 dark:text-slate-400 max-w-md mb-4">
                        Thử đổi bộ lọc đội hoặc từ khóa tìm kiếm.
                      </p>
                    </div>
                  </td>
                </tr>
              ) : dispatchedMembers.length > 0 ? (
                <>
                  {/* Nhóm 1: Quân số nòng cốt */}
                  {officialMembers.length > 0 && (
                    <>
                      <tr className="bg-slate-50 dark:bg-slate-800/80 border-y border-slate-200 dark:border-slate-700">
                        <td colSpan={8} className="px-4 py-2 text-xs font-bold text-slate-700 dark:text-slate-200">
                          <div className="flex items-center justify-between">
                            <span className="flex items-center gap-2">
                              <Shield size={14} className="text-blue-600 dark:text-blue-400" />
                              <span>
                                Thành viên {(teams.find((t) => t.id === selectedTeam)?.teamName) || 'đội'} ({officialMembers.length} người · {officialShiftsCount} ca)
                              </span>
                            </span>
                          </div>
                        </td>
                      </tr>
                      {officialMembers.map(renderGuardRow)}
                    </>
                  )}

                  {/* Nhóm 2: Nhân sự điều động tăng cường */}
                  <tr className="bg-amber-50/90 dark:bg-amber-950/40 border-y border-amber-200 dark:border-amber-800/60">
                    <td colSpan={8} className="px-4 py-2 text-xs font-bold text-amber-800 dark:text-amber-200">
                      <div className="flex items-center justify-between">
                        <span className="flex items-center gap-2">
                          <Zap size={14} className="text-amber-600 fill-amber-500" />
                          <span>
                            Tăng cường từ đội khác ({dispatchedMembers.length} người · {dispatchedShiftsCount} ca)
                          </span>
                        </span>
                      </div>
                    </td>
                  </tr>
                  {dispatchedMembers.map(renderGuardRow)}
                </>
              ) : (
                filteredGuards.map(renderGuardRow)
              )}
            </tbody>
          </table>
        </div>
      </div>
      )}

      {/* 4. TAB 2: GUARD TEAMS MANAGEMENT */}
      {activeTab === 'TEAMS' && (
        <GuardTeamsTab
          teams={teams}
          allGuards={guards}
          areas={areas}
          buildings={buildings}
          shifts={shifts}
          onTeamsUpdated={fetchData}
          isCreateModalOpen={isCreateTeamModalOpen}
          setIsCreateModalOpen={setIsCreateTeamModalOpen}
        />
      )}

      {/* 5. TAB 3: SHIFT REQUESTS (SWAP & LEAVE) */}
      {activeTab === 'REQUESTS' && (
        <ShiftRequestsTab onRequestsUpdated={fetchData} />
      )}

      {/* ========================================================
          MODAL: ADD / EDIT SHIFT
      ======================================================== */}
      {showShiftModal && (
        <div
          className="schedule-modal-backdrop"
          onClick={(e) => {
            if (e.target === e.currentTarget) {
              setShowShiftModal(false);
              setEditingShift(null);
            }
          }}
        >
          <div className="schedule-modal schedule-modal--md">
            <div className="schedule-modal__header">
              <div className="schedule-modal__header-left">
                <div className="schedule-modal__icon-badge">
                  <Shield size={18} />
                </div>
                <div className="schedule-modal__header-text">
                  <h3 className="schedule-modal__title">
                    {editingShift && editingShift.id ? 'Chỉnh Sửa Ca Trực' : 'Thêm Ca Trực'}
                  </h3>
                  <p className="schedule-modal__subtitle">
                    Chọn nhân viên, khung giờ và tòa trực
                  </p>
                </div>
              </div>
              <button
                type="button"
                className="schedule-modal__close-btn"
                onClick={() => {
                  setShowShiftModal(false);
                  setEditingShift(null);
                }}
                aria-label="Đóng"
              >
                <X size={18} />
              </button>
            </div>

            <form
              onSubmit={async (e) => {
                e.preventDefault();
                setShiftModalError(null);
                const form = e.target;
                const isEdit = Boolean(editingShift && editingShift.id);
                const shiftDateVal = shiftModalDate || form.shiftDate.value;
                const shiftType = shiftModalType || form.shiftType.value;
                const cfg = SHIFT_TYPES[shiftType] || SHIFT_TYPES.SHIFT_MORNING;

                if (!isEdit && isShiftSlotStartPast(shiftDateVal, shiftType)) {
                  setShiftModalError('Không thể tạo ca trực cho ngày hoặc khung giờ đã qua.');
                  return;
                }

                const finalBuildingId = guardHomeBuilding?.id || editingShift?.buildingId || null;

                const payload = {
                  guardId: shiftModalGuardId || form.guardId.value,
                  shiftDate: shiftDateVal,
                  shiftType: shiftType,
                  startTime: cfg.startTime,
                  endTime: cfg.endTime,
                  buildingId: finalBuildingId,
                  crossBuilding: false,
                  crossBuildingReason: null,
                  notes: form.notes ? form.notes.value : '',
                  status: form.status ? form.status.value : (editingShift?.status || 'SCHEDULED'),
                  isOvertime: form.isOvertime ? form.isOvertime.checked : (editingShift?.isOvertime || false)
                };

                try {
                  if (isEdit) {
                    await guardScheduleApi.updateShift(editingShift.id, payload);
                  } else {
                    await guardScheduleApi.createShift(payload);
                  }
                  setShowShiftModal(false);
                  setEditingShift(null);
                  fetchData();
                } catch (err) {
                  setShiftModalError(err.message || 'Lỗi lưu ca trực');
                }
              }}
            >
              <div className="schedule-modal__body">
                {shiftModalError && (
                  <div className="p-3 bg-rose-50 dark:bg-rose-950/50 border border-rose-200 dark:border-rose-800 rounded-lg text-xs text-rose-700 dark:text-rose-300 flex items-start gap-2">
                    <AlertCircle size={15} className="shrink-0 mt-0.5" />
                    <span>{shiftModalError}</span>
                  </div>
                )}
                <div className="schedule-form-group">
                  <label className="schedule-form-label">
                    <span>Nhân Viên Bảo Vệ</span>
                    <span className="required">*</span>
                  </label>
                  <Select
                    name="guardId"
                    value={shiftModalGuardId}
                    onChange={(e) => setShiftModalGuardId(e.target.value)}
                    required
                    options={[
                      { value: '', label: 'Chọn nhân viên bảo vệ' },
                      ...guards.map((g) => ({ value: g.id, label: `${g.fullName} (${g.userCode || 'NV-BV'})` })),
                    ]}
                  />
                </div>

                {/* Toà của đội */}
                <div className="schedule-form-group p-3 rounded-lg bg-slate-50 dark:bg-slate-800/60 border border-slate-200 dark:border-slate-700">
                  <div className="flex items-center gap-2 text-xs font-semibold text-slate-700 dark:text-slate-300">
                    <Building2 size={15} className="text-blue-600" />
                    <span>
                      Toà: <strong className="text-slate-900 dark:text-white font-bold">{guardHomeBuildingName}</strong> (theo đội)
                    </span>
                  </div>
                </div>

                <div className="schedule-form-row">
                  <div className="schedule-form-group">
                    <label className="schedule-form-label">
                      <span>Ngày Trực</span>
                      <span className="required">*</span>
                    </label>
                    <input
                      type="date"
                      name="shiftDate"
                      min={!(editingShift && editingShift.id) ? todayStr : undefined}
                      value={shiftModalDate}
                      onChange={(e) => {
                        const newDate = e.target.value;
                        setShiftModalDate(newDate);
                        setShiftModalError(null);
                        if (!(editingShift && editingShift.id) && isShiftSlotStartPast(newDate, shiftModalType)) {
                          const nextAvailable = getFirstAvailableShiftType(newDate);
                          if (nextAvailable) {
                            setShiftModalType(nextAvailable);
                          }
                        }
                      }}
                      required
                      className="schedule-form-input"
                    />
                  </div>

                  <div className="schedule-form-group">
                    <label className="schedule-form-label">
                      <span>Loại Ca</span>
                    </label>
                    <Select
                      name="shiftType"
                      value={shiftModalType}
                      onChange={(e) => {
                        setShiftModalType(e.target.value);
                        setShiftModalError(null);
                      }}
                      options={['SHIFT_MORNING', 'SHIFT_AFTERNOON', 'SHIFT_NIGHT'].map((type) => {
                        const cfg = SHIFT_TYPES[type];
                        const past = !(editingShift && editingShift.id) && isShiftSlotStartPast(shiftModalDate, type);
                        return {
                          value: type,
                          label: past ? `${cfg.label} (${cfg.time}) — Đã qua giờ` : `${cfg.label} (${cfg.time})`,
                          disabled: past,
                        };
                      })}
                    />
                  </div>
                </div>

                {editingShift && editingShift.id && (
                  <div className="schedule-form-group">
                    <label className="schedule-form-label">
                      <span>Trạng Thái Điểm Danh</span>
                    </label>
                    <Select
                      name="status"
                      defaultValue={editingShift.status}
                      options={[
                        { value: 'SCHEDULED', label: 'SCHEDULED (Lên lịch)' },
                        { value: 'CHECKED_IN', label: 'CHECKED_IN (Đang trực)' },
                        { value: 'COMPLETED', label: 'COMPLETED (Hoàn thành)' },
                        { value: 'ABSENT', label: 'ABSENT (Vắng mặt)' },
                      ]}
                    />
                  </div>
                )}

                <div className="schedule-form-group">
                  <label className="schedule-form-label">
                    <span>Ghi Chú Nhiệm Vụ</span>
                  </label>
                  <textarea
                    name="notes"
                    rows={2}
                    defaultValue={editingShift ? editingShift.notes : ''}
                    placeholder="Kiểm soát vào khu vực, trực màn hình an ninh hoặc tuần tra định kỳ..."
                    className="schedule-form-textarea"
                  />
                </div>

                <div className="schedule-form-group pt-1">
                  <label className="flex items-center gap-2 cursor-pointer text-xs font-semibold text-slate-700 dark:text-slate-300">
                    <input
                      type="checkbox"
                      name="isOvertime"
                      defaultChecked={editingShift ? !!editingShift.isOvertime : false}
                      className="rounded border-slate-300 text-blue-600 focus:ring-blue-500 h-4 w-4"
                    />
                    <span>Ca trực tăng ca / Sự kiện ngoài giờ (Overtime)</span>
                  </label>
                </div>
              </div>

              <div className="schedule-modal__footer">
                <button
                  type="button"
                  onClick={() => {
                    setShowShiftModal(false);
                    setEditingShift(null);
                  }}
                  className="schedule-btn-modal schedule-btn-modal--cancel"
                >
                  Hủy
                </button>
                <button
                  type="submit"
                  disabled={!(editingShift && editingShift.id) && isShiftSlotStartPast(shiftModalDate, shiftModalType)}
                  className="schedule-btn-modal schedule-btn-modal--submit disabled:opacity-50 disabled:cursor-not-allowed"
                >
                  Lưu Ca Trực
                </button>
              </div>
            </form>
          </div>
        </div>
      )}

      {/* ========================================================
          MODAL: BULK CLEAR SHIFTS
      ======================================================== */}
      {showBulkClearModal && (
        <div
          className="schedule-modal-backdrop"
          onClick={(e) => {
            if (e.target === e.currentTarget && !clearingShifts) {
              setShowBulkClearModal(false);
            }
          }}
        >
          <div className="schedule-modal schedule-modal--md max-w-lg">
            <div className="schedule-modal__header">
              <div className="schedule-modal__header-left">
                <div className="schedule-modal__icon-badge schedule-modal__icon-badge--warning bg-rose-50 text-rose-600 border-rose-200 dark:bg-rose-950/50 dark:text-rose-400 dark:border-rose-800">
                  <Trash2 size={18} />
                </div>
                <div className="schedule-modal__header-text">
                  <h3 className="schedule-modal__title text-rose-700 dark:text-rose-400">
                    Xóa Lịch Trực Tuần
                  </h3>
                  <p className="schedule-modal__subtitle">
                    Chỉ xóa các ca chưa diễn ra
                  </p>
                </div>
              </div>
              <button
                type="button"
                className="schedule-modal__close-btn"
                onClick={() => setShowBulkClearModal(false)}
                disabled={clearingShifts}
              >
                <X size={18} />
              </button>
            </div>

            <div className="schedule-modal__body space-y-4">
              {/* Week time frame info */}
              <div className="p-3 bg-slate-50 dark:bg-slate-800/60 border border-slate-200 dark:border-slate-700 rounded-xl flex items-center justify-between text-xs">
                <span className="text-slate-600 dark:text-slate-300">
                  Tuần: <strong>{weekDays[0].toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit' })} — {weekDays[6].toLocaleDateString('vi-VN', { day: '2-digit', month: '2-digit', year: 'numeric' })}</strong>
                </span>
                <span className="font-bold text-slate-800 dark:text-slate-100">
                  {shifts.length} ca trực
                </span>
              </div>

              {/* Scope Selection */}
              <div className="space-y-2.5">
                <label className="block text-xs font-bold text-slate-700 dark:text-slate-300">
                  Phạm vi xóa:
                </label>

                <div className="space-y-2">
                  <label className={`flex items-start gap-3 p-3 rounded-xl border cursor-pointer transition text-xs ${
                    bulkClearScope === 'ALL'
                      ? 'border-rose-300 bg-rose-50/50 dark:border-rose-800 dark:bg-rose-950/30'
                      : 'border-slate-200 dark:border-slate-700 hover:bg-slate-50 dark:hover:bg-slate-800/40'
                  }`}>
                    <input
                      type="radio"
                      name="bulkClearScope"
                      value="ALL"
                      checked={bulkClearScope === 'ALL'}
                      onChange={() => setBulkClearScope('ALL')}
                      className="mt-0.5 text-rose-600 focus:ring-rose-500"
                    />
                    <div>
                      <div className="font-bold text-slate-800 dark:text-slate-100">
                        Toàn bộ các đội
                      </div>
                      <div className="text-[11px] text-slate-500 dark:text-slate-400 mt-0.5">
                        Xóa tất cả ca chưa diễn ra trong tuần này.
                      </div>
                    </div>
                  </label>

                  {teams.length > 0 && (
                    <label className={`flex items-start gap-3 p-3 rounded-xl border cursor-pointer transition text-xs ${
                      bulkClearScope === 'TEAM'
                        ? 'border-rose-300 bg-rose-50/50 dark:border-rose-800 dark:bg-rose-950/30'
                        : 'border-slate-200 dark:border-slate-700 hover:bg-slate-50 dark:hover:bg-slate-800/40'
                    }`}>
                      <input
                        type="radio"
                        name="bulkClearScope"
                        value="TEAM"
                        checked={bulkClearScope === 'TEAM'}
                        onChange={() => setBulkClearScope('TEAM')}
                        className="mt-0.5 text-rose-600 focus:ring-rose-500"
                      />
                      <div className="flex-1">
                        <div className="font-bold text-slate-800 dark:text-slate-100">
                          Theo đội
                        </div>
                        <div className="text-[11px] text-slate-500 dark:text-slate-400 mt-0.5 mb-2">
                          Chỉ xóa ca của đội được chọn.
                        </div>

                        {bulkClearScope === 'TEAM' && (
                          <Select
                            value={bulkClearSelectedTeamId}
                            onChange={(e) => setBulkClearSelectedTeamId(e.target.value)}
                            options={teams.map((t) => ({ value: t.id, label: t.teamName }))}
                          />
                        )}
                      </div>
                    </label>
                  )}
                </div>
              </div>

              {/* Safe Note Alert */}
              <div className="p-3 bg-amber-50 dark:bg-amber-950/40 border border-amber-200 dark:border-amber-800/80 rounded-xl text-xs text-amber-800 dark:text-amber-200 flex items-start gap-2.5">
                <AlertCircle size={16} className="text-amber-600 shrink-0 mt-0.5" />
                <div className="leading-relaxed text-[11px]">
                  Các ca đang trực hoặc đã hoàn thành sẽ được giữ nguyên.
                </div>
              </div>
            </div>

            <div className="schedule-modal__footer flex items-center justify-end gap-2">
              <button
                type="button"
                onClick={() => setShowBulkClearModal(false)}
                disabled={clearingShifts}
                className="schedule-btn-secondary"
              >
                Hủy
              </button>
              <button
                type="button"
                onClick={handleExecuteBulkClear}
                disabled={clearingShifts || bulkClearTargetShiftsCount === 0}
                className="px-4 py-2 text-xs font-bold rounded-xl bg-rose-600 hover:bg-rose-700 text-white shadow-sm transition flex items-center gap-1.5 disabled:opacity-50 disabled:cursor-not-allowed"
              >
                <Trash2 size={14} />
                <span>
                  {clearingShifts
                    ? 'Đang xóa...'
                    : `Xóa ${bulkClearTargetShiftsCount} ca`}
                </span>
              </button>
            </div>
          </div>
        </div>
      )}

      {/* ========================================================
          MODAL: DEMAND-DRIVEN STAFFING WIZARD
      ======================================================== */}
      <StaffingWizardModal
        isOpen={showWizardModal}
        onClose={() => setShowWizardModal(false)}
        guards={guards}
        teams={teams}
        areas={areas}
        buildings={buildings}
        currentWeekMonday={weekDays[0]}
        defaultTeamId={selectedTeam}
        onSuccess={() => {
          fetchData();
        }}
      />

      {/* ========================================================
          MODAL: EXPORT PAYROLL TIMESHEET EXCEL
      ======================================================== */}
      <ExportTimesheetModal
        isOpen={showExportModal}
        onClose={() => setShowExportModal(false)}
        teams={teams}
        currentDate={currentDate}
      />

      {/* ========================================================
          DRAWER: XỬ LÝ VẮNG MẶT & LỊCH SỬ ĐIỀU CHỈNH (V154)
      ======================================================== */}
      {showAbsenceDrawer && (
        <div
          className="fixed inset-0 z-[1050] bg-slate-950/50 backdrop-blur-[1px] flex justify-end"
          onClick={(e) => {
            if (e.target === e.currentTarget) setShowAbsenceDrawer(false);
          }}
        >
          <aside
            role="dialog"
            aria-modal="true"
            aria-labelledby="absence-drawer-title"
            className="w-full max-w-4xl h-full bg-white dark:bg-slate-900 border-l border-slate-200 dark:border-slate-800 shadow-2xl flex flex-col"
          >
            <div className="schedule-modal__header shrink-0">
              <div className="schedule-modal__header-left">
                <div className="schedule-modal__icon-badge !bg-rose-50 !border-rose-200 !text-rose-600 dark:!bg-rose-950/60 dark:!border-rose-900 dark:!text-rose-400">
                  <UserX size={18} />
                </div>
                <div className="schedule-modal__header-text">
                  <h3 id="absence-drawer-title" className="schedule-modal__title">Xử Lý Vắng Mặt</h3>
                  <p className="schedule-modal__subtitle">
                    Xác nhận bảo vệ có mặt và tra cứu lịch sử đã điều chỉnh theo ngày
                  </p>
                </div>
              </div>
              <button
                type="button"
                className="schedule-modal__close-btn"
                onClick={() => setShowAbsenceDrawer(false)}
                aria-label="Đóng"
              >
                <X size={18} />
              </button>
            </div>
            <div className="flex-1 overflow-y-auto p-5 sm:p-6">
              <AbsenceAdjustmentTab
                teams={teams}
                buildings={buildings}
                onChanged={() => {
                  refreshAbsenceCount();
                  fetchData();
                }}
              />
            </div>
          </aside>
        </div>
      )}

      {/* ========================================================
          MODAL: XÁC NHẬN CÓ MẶT TRỰC TIẾP TỪ THẺ CA VẮNG MẶT
      ======================================================== */}
      <ConfirmPresenceModal
        item={confirmPresenceItem}
        onClose={() => setConfirmPresenceItem(null)}
        onSuccess={async (message) => {
          setPresenceToast(message);
          await Promise.all([refreshAbsenceCount(), fetchData()]);
        }}
      />
    </div>
  );
}
