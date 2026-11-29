//! Async HTTP client for MyTIM API (`api.tim.it`), preserving exact headers and pagination.

use std::time::Duration;

use dashboard_tim_core::constants::TimDefaults;
use dashboard_tim_core::models::{DashboardError, DataMovement, RenewalEvent, SimLine};
use dashboard_tim_core::tim_payload::{
    extract_aggr_dati_info, extract_dati_page, parse_data_movements_payload,
    parse_renewals_payload, parse_sim_lines_payload,
};
use jiff::Zoned;
use rand::Rng;
use reqwest::header::{
    ACCEPT, AUTHORIZATION, HeaderMap, HeaderName, HeaderValue, ORIGIN, REFERER, USER_AGENT,
};
use serde_json::Value;
use tokio_util::sync::CancellationToken;
use tracing::info;

fn hex24() -> String {
    let mut bytes = [0u8; 12];
    rand::rng().fill(&mut bytes);
    let mut out = String::with_capacity(24);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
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

    fn build_headers(&self, url: &str) -> Result<HeaderMap, DashboardError> {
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

        if url.contains("movements") || url.contains("api/linea") {
            headers.insert(
                HeaderName::from_static("devicetype"),
                HeaderValue::from_static("ANDROID"),
            );
            headers.insert(
                HeaderName::from_static("clientversion"),
                HeaderValue::from_static("1"),
            );
        }
        Ok(headers)
    }

    async fn get_json(
        &self,
        path: &str,
        params: Option<&[(&str, &str)]>,
        cancel: &CancellationToken,
    ) -> Result<Value, DashboardError> {
        let url = format!("{}{}", self.base_url, path);
        let headers = self.build_headers(&url)?;

        let mut req = self.http.get(&url).headers(headers);
        if let Some(q) = params {
            req = req.query(q);
        }

        let response = tokio::select! {
            _ = cancel.cancelled() => {
                return Err(DashboardError::Api("Operazione annullata.".to_string()));
            }
            res = req.send() => {
                res.map_err(|e| DashboardError::Api(format!("Errore di rete verso TIM: {e}")))?
            }
        };

        let status = response.status();
        if status.as_u16() == 401 || status.as_u16() == 403 {
            return Err(DashboardError::Auth(
                "Sessione MyTIM scaduta o non autorizzata.".to_string(),
            ));
        }
        if status.as_u16() >= 400 {
            return Err(DashboardError::Api(format!(
                "Risposta HTTP {} da MyTIM ({path}).",
                status.as_u16()
            )));
        }

        let payload: Value = tokio::select! {
            _ = cancel.cancelled() => {
                return Err(DashboardError::Api("Operazione annullata.".to_string()));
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

    pub async fn get_aggregate_summary(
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

    pub async fn get_data_movements(
        &self,
        msisdn: &str,
        prof: &str,
        aggr_payload: Option<&Value>,
        cancel: &CancellationToken,
    ) -> Result<Vec<DataMovement>, DashboardError> {
        let owned_aggr;
        let aggr = match aggr_payload {
            Some(v) => v,
            None => {
                owned_aggr = self.get_aggregate_summary(msisdn, prof, cancel).await?;
                &owned_aggr
            }
        };

        let Some((dati_events, boundary_str)) = extract_aggr_dati_info(aggr) else {
            info!("Profilo {prof} non disponibile o senza eventi DATI per {msisdn}");
            return Ok(Vec::new());
        };

        let total_events_str = dati_events.to_string();
        let mut page_payloads: Vec<Value> = Vec::new();
        let mut page_number = "null".to_string();
        let mut next_flag = "null".to_string();
        let mut last_id = "null".to_string();
        let mut last_cdr_key = "null".to_string();

        // Guardrail anti-loop infinito (max 50 pages)
        for _ in 0..50 {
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

            let Some(page) = extract_dati_page(&payload) else {
                break;
            };
            let has_items = !page.details.is_empty();
            let current_page = page.current_page;
            let total_pages = page.total_pages;
            let next_id = page.last_event_id;
            let next_cdr = page.last_event_cdr_key;

            page_payloads.push(payload);

            if current_page >= total_pages || !has_items {
                break;
            }
            next_flag = "Y".to_string();
            last_id = next_id;
            last_cdr_key = next_cdr;
            page_number = (current_page + 1).to_string();
        }

        let mut raw_details = Vec::new();
        for payload in &page_payloads {
            if let Some(page) = extract_dati_page(payload) {
                raw_details.extend(page.details);
            }
        }

        Ok(parse_data_movements_payload(msisdn, &raw_details, prof))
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
        match self
            .get_json(
                &format!("/api/balanceMovements/{msisdn}/ATTRINN"),
                Some(&params),
                cancel,
            )
            .await
        {
            Ok(payload) => Ok(parse_renewals_payload(msisdn, &payload)),
            Err(DashboardError::Auth(e)) => Err(DashboardError::Auth(e)),
            Err(_) => Ok(Vec::new()),
        }
    }
}
