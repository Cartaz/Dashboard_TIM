//! Async HTTP client for MyTIM API (`api.tim.it`), preserving exact headers and pagination.

use std::time::Duration;

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{DashboardError, RenewalEvent, SimLine};
use dashboard_tim_core::tim_payload::{
    ParsedMovements, extract_aggr_dati_info, extract_dati_page, parse_data_movements_payload,
    parse_renewals_payload, parse_sim_lines_payload,
};
use jiff::Zoned;
use reqwest::header::{
    ACCEPT, AUTHORIZATION, HeaderMap, HeaderName, HeaderValue, ORIGIN, REFERER, USER_AGENT,
};
use serde_json::Value;
use tokio_util::sync::CancellationToken;
use tracing::info;

const MAX_PAGES: u32 = 50;

fn hex24() -> String {
    format!("{:024x}", rand::random::<u128>() >> 32)
}

pub struct TimApiClient {
    auth_token: String,
    base_url: String,
    http: reqwest::Client,
    session_id: String,
    business_id: String,
}

impl TimApiClient {
    pub fn new(auth_token: impl Into<String>) -> Result<Self, DashboardError> {
        Self::with_base_url(
            auth_token,
            TimDefaults::API_BASE_URL,
            Duration::from_secs(TimDefaults::REQUEST_TIMEOUT_SECONDS),
        )
    }

    pub fn with_base_url(
        auth_token: impl Into<String>,
        base_url: impl Into<String>,
        timeout: Duration,
    ) -> Result<Self, DashboardError> {
        let http = reqwest::Client::builder()
            .timeout(timeout)
            .connect_timeout(Duration::from_secs(10))
            .build()
            .map_err(|e| DashboardError::Api(format!("Impossibile creare client HTTP: {e}")))?;

        Ok(Self {
            auth_token: auth_token.into().trim().to_string(),
            base_url: base_url.into().trim_end_matches('/').to_string(),
            http,
            session_id: hex24(),
            business_id: hex24(),
        })
    }

    pub fn auth_token(&self) -> &str {
        &self.auth_token
    }

    fn build_headers(&self) -> Result<HeaderMap, DashboardError> {
        let now = Zoned::now();
        let date_str = now.strftime("%Y-%m-%d").to_string();
        let ms = now.subsec_nanosecond() / 1_000_000;
        let time_str = format!("{}.{ms:03}", now.strftime("%H:%M:%S"));

        let mut headers = HeaderMap::new();
        headers.insert(ACCEPT, HeaderValue::from_static("application/json"));
        headers.insert(
            AUTHORIZATION,
            HeaderValue::from_str(&format!("Bearer {}", self.auth_token)).map_err(|_| {
                DashboardError::Auth("Token MyTIM contiene caratteri non validi.".to_string())
            })?,
        );
        headers.insert(
            HeaderName::from_static("channel"),
            HeaderValue::from_static("MYTIMWEB"),
        );
        headers.insert(
            HeaderName::from_static("sourcesystem"),
            HeaderValue::from_static("WEB"),
        );
        headers.insert(
            HeaderName::from_static("sessionid"),
            HeaderValue::from_str(&self.session_id).expect("hex ascii"),
        );
        headers.insert(
            HeaderName::from_static("businessid"),
            HeaderValue::from_str(&self.business_id).expect("hex ascii"),
        );
        headers.insert(
            HeaderName::from_static("transactionid"),
            HeaderValue::from_str(&hex24().to_ascii_uppercase()).expect("hex ascii"),
        );
        headers.insert(
            HeaderName::from_static("messageid"),
            HeaderValue::from_str(&hex24()).expect("hex ascii"),
        );
        headers.insert(
            HeaderName::from_static("interactiondate-date"),
            HeaderValue::from_str(&date_str).expect("ascii date"),
        );
        headers.insert(
            HeaderName::from_static("interactiondate-time"),
            HeaderValue::from_str(&time_str).expect("ascii time"),
        );
        headers.insert(ORIGIN, HeaderValue::from_static(TimDefaults::MYTIM_ORIGIN));
        headers.insert(
            REFERER,
            HeaderValue::from_str(&format!("{}/", TimDefaults::MYTIM_ORIGIN)).expect("ascii url"),
        );
        headers.insert(
            USER_AGENT,
            HeaderValue::from_static(TimDefaults::USER_AGENT),
        );
        Ok(headers)
    }

    async fn get_json(
        &self,
        path: &str,
        params: Option<&[(&str, &str)]>,
        cancel: &CancellationToken,
    ) -> Result<Value, DashboardError> {
        let url = format!("{}{}", self.base_url, path);
        let headers = self.build_headers()?;

        let mut req = self.http.get(&url).headers(headers);
        if let Some(q) = params {
            req = req.query(q);
        }

        let response = tokio::select! {
            _ = cancel.cancelled() => {
                return Err(DashboardError::Cancelled);
            }
            res = req.send() => {
                res.map_err(|e| DashboardError::Api(format!("Errore di rete verso TIM: {}", e.without_url())))?
            }
        };

        let status = response.status();
        if status.as_u16() == 401 || status.as_u16() == 403 {
            return Err(DashboardError::Auth(
                "Sessione MyTIM scaduta o non autorizzata.".to_string(),
            ));
        }
        if status.as_u16() >= 400 {
            // The path contains the phone number: only its last segment is safe to show and log.
            let endpoint = path.rsplit('/').next().unwrap_or_default();
            return Err(DashboardError::Api(format!(
                "Risposta HTTP {} da MyTIM ({endpoint}).",
                status.as_u16()
            )));
        }

        let payload: Value = tokio::select! {
            _ = cancel.cancelled() => {
                return Err(DashboardError::Cancelled);
            }
            res = response.json::<Value>() => {
                res.map_err(|_| DashboardError::Api("Risposta MyTIM non in formato JSON valido.".to_string()))?
            }
        };

        if !payload.is_object() {
            return Err(DashboardError::Api(
                "Struttura risposta MyTIM non riconosciuta.".to_string(),
            ));
        }
        Ok(payload)
    }

    pub async fn get_sim_lines(
        &self,
        cancel: &CancellationToken,
    ) -> Result<Vec<SimLine>, DashboardError> {
        let payload = self.get_json("/api/v6/consistenze", None, cancel).await?;
        parse_sim_lines_payload(&payload)
    }

    async fn get_aggregate_summary(
        &self,
        msisdn: &str,
        prof: &str,
        cancel: &CancellationToken,
    ) -> Result<Value, DashboardError> {
        let params = [
            ("prof", prof),
            ("order", "1"),
            ("boundaryCR", "null"),
            ("pageWidth", "5"),
            ("commonAggrInfo", "Y"),
            ("chargedTraffic", "Y"),
            ("unchargedTraffic", "Y"),
            ("next", "null"),
            ("id", "null"),
            ("cdrKey", "null"),
            ("pageNumber", "null"),
            ("totalEvents", "null"),
        ];
        self.get_json(
            &format!("/api/balanceMovements/{msisdn}/AGGR"),
            Some(&params),
            cancel,
        )
        .await
    }

    /// Downloads every DATI movement of a profile. A page that fails, repeats, comes back empty
    /// too early or exceeds the page limit is an error.
    pub async fn get_data_movements(
        &self,
        msisdn: &str,
        prof: &str,
        cancel: &CancellationToken,
    ) -> Result<ParsedMovements, DashboardError> {
        let aggr = self.get_aggregate_summary(msisdn, prof, cancel).await?;
        let Some((dati_events, boundary_str)) = extract_aggr_dati_info(&aggr)? else {
            info!("Profilo {prof} senza eventi DATI");
            return Ok(ParsedMovements::default());
        };

        let total_events_str = dati_events.to_string();
        let mut pages: Vec<Value> = Vec::new();
        let mut page_number = "null".to_string();
        let mut next_flag = "null".to_string();
        let mut last_id = "null".to_string();
        let mut last_cdr_key = "null".to_string();

        for current_page in 1..=MAX_PAGES {
            let params = [
                ("prof", prof),
                ("order", "1"),
                ("boundaryCR", boundary_str.as_str()),
                ("pageWidth", total_events_str.as_str()),
                ("commonAggrInfo", "Y"),
                ("chargedTraffic", "Y"),
                ("unchargedTraffic", "Y"),
                ("next", next_flag.as_str()),
                ("id", last_id.as_str()),
                ("cdrKey", last_cdr_key.as_str()),
                ("pageNumber", page_number.as_str()),
                ("totalEvents", total_events_str.as_str()),
            ];
            let payload = self
                .get_json(
                    &format!("/api/balanceMovements/{msisdn}/DATI"),
                    Some(&params),
                    cancel,
                )
                .await?;

            let page = extract_dati_page(&payload)?;
            if let Some(previous) = pages.last()
                && !page.details.is_empty()
                && extract_dati_page(previous)?.details == page.details
            {
                return Err(DashboardError::Api(
                    "MyTIM ha ripetuto la stessa pagina di movimenti.".to_string(),
                ));
            }
            let finished = current_page >= page.total_pages;
            if page.details.is_empty() && !finished {
                return Err(DashboardError::Api(
                    "MyTIM ha interrotto l'elenco dei movimenti.".to_string(),
                ));
            }
            next_flag = "Y".to_string();
            last_id = page.last_event_id;
            last_cdr_key = page.last_event_cdr_key;
            page_number = (current_page + 1).to_string();
            pages.push(payload);

            if finished {
                break;
            }
            if current_page == MAX_PAGES {
                return Err(DashboardError::Api(format!(
                    "MyTIM ha più di {MAX_PAGES} pagine di movimenti."
                )));
            }
        }

        let mut raw_details = Vec::new();
        for payload in &pages {
            raw_details.extend(extract_dati_page(payload)?.details);
        }
        Ok(ParsedMovements {
            missing: dati_events.saturating_sub(raw_details.len()),
            ..parse_data_movements_payload(msisdn, &raw_details, prof)
        })
    }

    pub async fn get_renewals(
        &self,
        msisdn: &str,
        prof: &str,
        cancel: &CancellationToken,
    ) -> Result<Vec<RenewalEvent>, DashboardError> {
        let params = [
            ("prof", prof),
            ("order", "1"),
            ("boundaryCR", "null"),
            ("pageWidth", "20"),
            ("commonAggrInfo", "Y"),
            ("chargedTraffic", "Y"),
            ("unchargedTraffic", "Y"),
            ("next", "null"),
            ("id", "null"),
            ("cdrKey", "null"),
            ("pageNumber", "null"),
            ("totalEvents", "20"),
        ];
        let payload = self
            .get_json(
                &format!("/api/balanceMovements/{msisdn}/ATTRINN"),
                Some(&params),
                cancel,
            )
            .await?;
        parse_renewals_payload(msisdn, &payload)
    }
}
