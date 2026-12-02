package com.leads.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.WhatsAppApiException;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.service.WhatsAppGraphApiClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

/** Step 7.4 (module 11 P3): Meta error codes, the action messages, and the send-failure hook in the Graph client. */
class MetaErrorsTest {

    @Test
    void tokenCodesMapToAStatusAndOtherCodesDoNot() {
        assertEquals(MetaErrors.TokenStatus.EXPIRED, MetaErrors.tokenStatusFor(190));
        assertEquals(MetaErrors.TokenStatus.REVOKED, MetaErrors.tokenStatusFor(10));
        assertEquals(MetaErrors.TokenStatus.REVOKED, MetaErrors.tokenStatusFor(200));
        assertEquals(MetaErrors.TokenStatus.REVOKED, MetaErrors.tokenStatusFor(131005));
        assertNull(MetaErrors.tokenStatusFor(100));
        assertNull(MetaErrors.tokenStatusFor(null));
    }

    @Test
    void knownCodesGetAnActionMessageWithMetasTextOthersKeepMetasText() {
        assertTrue(MetaErrors.describe(190, "Session has expired").startsWith("The access token has expired"));
        assertTrue(MetaErrors.describe(190, "Session has expired").endsWith("(Meta: Session has expired)"));
        assertTrue(MetaErrors.describe(133010, null).contains("not registered"));
        assertEquals("Something else", MetaErrors.describe(131026, "Something else"));
        assertEquals("raw", MetaErrors.describe(null, "raw"));
    }

    @Test
    void theGraphClientKeepsMetasCodeAndReportsAnExpiredTokenForTheNumber() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer meta = MockRestServiceServer.bindTo(rest).build();
        WhatsAppTokenStatusStore store = mock(WhatsAppTokenStatusStore.class);
        WhatsAppGraphApiClient client = new WhatsAppGraphApiClient(rest, new ObjectMapper(), store);
        ReflectionTestUtils.setField(client, "defaultBaseUrl", "https://graph.example.test/v23.0");
        meta.expect(requestTo("https://graph.example.test/v23.0/pn-1/messages")).andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":{\"message\":\"Error validating access token: Session has expired\",\"type\":\"OAuthException\",\"code\":190,\"error_subcode\":463}}"));
        WhatsAppConfiguration config = WhatsAppConfiguration.builder().id(7L).phoneNumberId("pn-1").accessToken("EAAG-secret").build();

        WhatsAppApiException ex = assertThrows(WhatsAppApiException.class, () -> client.sendTextMessage(config, "971500000000", "hi"));
        assertEquals(190, ex.getMetaCode());
        assertEquals(463, ex.getMetaSubcode());
        assertTrue(ex.getMessage().contains("permanent system-user token"));
        assertFalse(ex.getMessage().contains("EAAG-secret"), "never the token");
        ArgumentCaptor<WhatsAppApiException> seen = ArgumentCaptor.forClass(WhatsAppApiException.class);
        verify(store).onMetaError(eq(config), seen.capture());
        assertEquals(190, seen.getValue().getMetaCode());
    }

    @Test
    void anErrorFromTheExpiryCheckIsNotReportedAsTheNumbersTokenProblem() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer meta = MockRestServiceServer.bindTo(rest).build();
        WhatsAppTokenStatusStore store = mock(WhatsAppTokenStatusStore.class);
        WhatsAppGraphApiClient client = new WhatsAppGraphApiClient(rest, new ObjectMapper(), store);
        ReflectionTestUtils.setField(client, "defaultBaseUrl", "https://graph.example.test/v23.0");
        meta.expect(request -> assertTrue(request.getURI().getPath().endsWith("/debug_token"))).andRespond(withStatus(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON).body("{\"error\":{\"message\":\"Invalid OAuth access token\",\"code\":190}}"));
        WhatsAppConfiguration config = WhatsAppConfiguration.builder().id(8L).phoneNumberId("pn-2").accessToken("t").appId("a").appSecret("s").build();
        assertThrows(WhatsAppApiException.class, () -> client.tokenExpiry(config));
        verify(store, never()).onMetaError(eq(config), any());
    }
}
