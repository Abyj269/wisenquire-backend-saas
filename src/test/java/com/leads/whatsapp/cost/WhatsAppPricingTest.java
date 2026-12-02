package com.leads.whatsapp.cost;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.dto.whatsapp.WhatsAppWebhookPayload;
import com.leads.exception.WhatsAppApiException;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.service.WhatsAppGraphApiClient;
import com.leads.whatsapp.WhatsAppTokenStatusStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static com.leads.whatsapp.cost.WhatsAppPricing.Market.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Step 7.5 (module 23 P3): Meta's pricing terms, the status-webhook pricing fields and the pricing-analytics request. */
class WhatsAppPricingTest {

    @Test
    void theMarketComesFromTheRecipientsCallingCode() {
        assertEquals(IN, WhatsAppPricing.marketOf("919876543210"));
        assertEquals(AE, WhatsAppPricing.marketOf("971501234567"));
        assertEquals(SA, WhatsAppPricing.marketOf("966501234567"));
        assertEquals(KW, WhatsAppPricing.marketOf("96551234567"));
        assertEquals(OM, WhatsAppPricing.marketOf("96891234567"));
        assertEquals(QA, WhatsAppPricing.marketOf("97433123456"));
        assertEquals(IQ, WhatsAppPricing.marketOf("9647701234567"));
        assertEquals(REST_OF_MIDDLE_EAST, WhatsAppPricing.marketOf("97333123456"), "Bahrain");
        assertEquals(REST_OF_MIDDLE_EAST, WhatsAppPricing.marketOf("962791234567"), "Jordan");
        assertEquals(OTHER, WhatsAppPricing.marketOf("447700900123"));
        assertEquals(IN, WhatsAppPricing.marketOf("+91 98765 43210"), "formatting is ignored");
        assertNull(WhatsAppPricing.marketOf(null), "no number (e.g. a BSUID recipient)");
        assertNull(WhatsAppPricing.marketOf("12345"));
    }

    @Test
    void categoriesAndTypesAreNormalisedAndOnlyRegularMessagesAreCharged() {
        assertEquals("AUTHENTICATION_INTERNATIONAL", WhatsAppPricing.category("authentication-international"));
        assertEquals("MARKETING_LITE", WhatsAppPricing.category("marketing_lite"));
        assertEquals("UNKNOWN", WhatsAppPricing.category(null));
        assertEquals(WhatsAppPricing.Category.AUTHENTICATION_INTERNATIONAL, WhatsAppPricing.rateCategory("authentication-international"));
        assertNull(WhatsAppPricing.rateCategory("group_marketing"), "no rate can be entered for categories outside the list");

        assertTrue(WhatsAppPricing.chargeable("REGULAR", null));
        assertTrue(WhatsAppPricing.chargeable("REGULAR", false), "type decides; billable is being deprecated");
        assertFalse(WhatsAppPricing.chargeable("FREE_CUSTOMER_SERVICE", true));
        assertFalse(WhatsAppPricing.chargeable("FREE_ENTRY_POINT", null));
        assertTrue(WhatsAppPricing.chargeable(null, true), "old payloads without a type");
        assertFalse(WhatsAppPricing.chargeable(null, null));
    }

    @Test
    void theStatusWebhookPricingIsRead() throws Exception {
        String pmp = "{\"entry\":[{\"changes\":[{\"value\":{\"metadata\":{\"phone_number_id\":\"pn\"},\"statuses\":[{\"id\":\"wamid.1\",\"status\":\"delivered\","
                + "\"timestamp\":\"1764633600\",\"recipient_id\":\"919876543210\",\"pricing\":{\"billable\":true,\"pricing_model\":\"PMP\","
                + "\"type\":\"regular\",\"category\":\"authentication-international\",\"new_field\":1}}]}}]}]}";
        WhatsAppWebhookPayload.Status s = new ObjectMapper().readValue(pmp, WhatsAppWebhookPayload.class)
                .getEntry().get(0).getChanges().get(0).getValue().getStatuses().get(0);
        assertEquals("PMP", s.getPricing().getPricingModel());
        assertEquals("regular", s.getPricing().getType());
        assertEquals("authentication-international", s.getPricing().getCategory());
        assertTrue(s.getPricing().getBillable());
        assertNull(s.getConversation());

        String cbp = "{\"entry\":[{\"changes\":[{\"value\":{\"statuses\":[{\"id\":\"wamid.2\",\"status\":\"sent\",\"timestamp\":\"1\",\"recipient_id\":\"9715\","
                + "\"conversation\":{\"id\":\"conv-1\",\"origin\":{\"type\":\"service\"}},\"pricing\":{\"billable\":false,\"pricing_model\":\"CBP\",\"category\":\"service\"}}]}}]}]}";
        WhatsAppWebhookPayload.Status old = new ObjectMapper().readValue(cbp, WhatsAppWebhookPayload.class)
                .getEntry().get(0).getChanges().get(0).getValue().getStatuses().get(0);
        assertEquals("conv-1", old.getConversation().getId());
        assertNull(old.getPricing().getType());
        assertFalse(WhatsAppPricing.chargeable(WhatsAppPricing.type(old.getPricing().getType()), old.getPricing().getBillable()));
    }

    @Test
    void pricingAnalyticsUsesTheNumbersOwnTokenAndATokenErrorIsReportedForTheNumber() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer meta = MockRestServiceServer.bindTo(rest).build();
        WhatsAppTokenStatusStore store = mock(WhatsAppTokenStatusStore.class);
        WhatsAppGraphApiClient client = new WhatsAppGraphApiClient(rest, new ObjectMapper(), store);
        ReflectionTestUtils.setField(client, "defaultBaseUrl", "https://graph.example.test/v23.0");
        WhatsAppConfiguration config = WhatsAppConfiguration.builder().id(9L).phoneNumberId("pn-9").wabaId("waba-9").accessToken("EAAG-own").build();

        meta.expect(r -> {
            String q = r.getURI().getRawQuery();
            assertEquals("/v23.0/waba-9", r.getURI().getPath());
            assertTrue(q.contains("pricing_analytics.start(1764547200).end(1764633600).granularity(HALF_HOUR)"), q);
            assertTrue(q.contains("dimensions(%5BPHONE,PRICING_CATEGORY,PRICING_TYPE,COUNTRY%5D)"), q);
            assertTrue(q.startsWith("fields=currency,"), q);
            assertEquals("Bearer EAAG-own", r.getHeaders().getFirst("Authorization"));
        }).andRespond(withSuccess("{\"currency\":\"INR\",\"pricing_analytics\":{\"data\":[]}}", MediaType.APPLICATION_JSON));
        assertEquals("INR", client.pricingAnalytics(config, "waba-9", 1764547200L, 1764633600L, "HALF_HOUR").path("currency").asText());

        meta.reset();
        meta.expect(r -> { }).andRespond(withStatus(HttpStatus.UNAUTHORIZED).contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"message\":\"Session has expired\",\"code\":190}}"));
        WhatsAppApiException ex = assertThrows(WhatsAppApiException.class, () -> client.pricingAnalytics(config, "waba-9", 1L, 2L, "HALF_HOUR"));
        assertEquals(190, ex.getMetaCode());
        ArgumentCaptor<WhatsAppApiException> seen = ArgumentCaptor.forClass(WhatsAppApiException.class);
        verify(store).onMetaError(eq(config), seen.capture());
        assertEquals(190, seen.getValue().getMetaCode());
    }
}
