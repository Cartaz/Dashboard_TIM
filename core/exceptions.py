"""Eccezioni di dominio per Dashboard TIM."""

from __future__ import annotations


class DashboardTimError(Exception):
    """Errore base dell'applicazione."""


class TimAuthError(DashboardTimError):
    """Sessione MyTIM mancante, scaduta o non autorizzata."""


class TimApiError(DashboardTimError):
    """Errore di comunicazione o formato inatteso dalle API TIM."""


class SyncInProgressError(DashboardTimError):
    """Un'operazione di sincronizzazione o login è già in corso."""
