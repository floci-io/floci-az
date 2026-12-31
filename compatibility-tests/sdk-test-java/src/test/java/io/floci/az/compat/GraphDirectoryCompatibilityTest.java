package io.floci.az.compat;

import com.microsoft.graph.models.Group;
import com.microsoft.graph.models.PasswordProfile;
import com.microsoft.graph.models.ReferenceCreate;
import com.microsoft.graph.models.User;
import com.microsoft.graph.models.UserCollectionResponse;
import com.microsoft.graph.models.odataerrors.ODataError;
import com.microsoft.graph.serviceclient.GraphServiceClient;
import com.microsoft.graph.users.item.getmembergroups.GetMemberGroupsPostRequestBody;
import com.microsoft.kiota.authentication.AnonymousAuthenticationProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Microsoft Graph SDK for Java against floci-az's directory slice: look a user up by mail, create a
 * security group, add and remove the user as a member, and delete the group (floci-io/floci-az#836).
 *
 * <p>floci-az's Graph slice does not check bearer tokens, so the client is anonymous: that keeps the test
 * about the Graph wire shapes, while {@link EntraCompatibilityTest} covers acquiring the tokens.
 */
@DisplayName("Microsoft Graph SDK: users and groups")
class GraphDirectoryCompatibilityTest {

    private static final String DEV_USER_MAIL = "dev-user@floci-az.local";

    private static GraphServiceClient graph;

    @BeforeAll
    static void setup() {
        EmulatorConfig.assumeEmulatorRunning();
        graph = new GraphServiceClient(new AnonymousAuthenticationProvider());
        graph.getRequestAdapter().setBaseUrl(EmulatorConfig.httpBase() + "/v1.0");
    }

    private static User devUser() {
        UserCollectionResponse users = graph.users().get(request ->
                request.queryParameters.filter = "mail eq '" + DEV_USER_MAIL.toUpperCase() + "'");
        assertNotNull(users);
        assertEquals(1, users.getValue().size(), "mail eq finds exactly the dev user, ignoring case");
        return users.getValue().getFirst();
    }

    @Test
    @DisplayName("users filtered by mail answer the default user properties")
    void usersFilteredByMail() {
        User user = devUser();
        assertEquals(DEV_USER_MAIL, user.getMail());
        assertEquals(DEV_USER_MAIL, user.getUserPrincipalName());
        assertNotNull(user.getId());
        assertTrue(user.getBusinessPhones().isEmpty());

        UserCollectionResponse none = graph.users().get(request ->
                request.queryParameters.filter = "mail eq 'nobody-" + UUID.randomUUID() + "@floci-az.local'");
        assertTrue(none.getValue().isEmpty());
    }

    @Test
    @DisplayName("a guest is created, found by mail or userPrincipalName with its userType, and deleted")
    void guestLifecycle() {
        String nickname = "floci-guest-" + UUID.randomUUID().toString().substring(0, 8);
        String address = nickname + "@partner.test";
        PasswordProfile password = new PasswordProfile();
        password.setPassword(UUID.randomUUID().toString());
        User request = new User();
        request.setAccountEnabled(true);
        request.setDisplayName(nickname);
        request.setMailNickname(nickname);
        request.setMail(address);
        request.setUserPrincipalName(nickname + "_partner.test#EXT#@floci-az.local");
        request.setUserType("Guest");
        request.setPasswordProfile(password);
        User created = graph.users().post(request);
        assertNotNull(created);
        try {
            List<User> found = graph.users().get(lookup -> {
                lookup.queryParameters.filter = "mail eq '" + address + "' or userPrincipalName eq '" + address + "'";
                lookup.queryParameters.select = new String[] {"id", "mail", "userPrincipalName", "userType"};
            }).getValue();
            assertEquals(1, found.size());
            assertEquals(created.getId(), found.getFirst().getId());
            assertEquals("Guest", found.getFirst().getUserType());
            assertEquals(address, found.getFirst().getMail());
        } finally {
            graph.users().byUserId(created.getId()).delete();
        }
    }

    @Test
    @DisplayName("a security group is created, gains and loses a member, and is deleted")
    void securityGroupLifecycle() {
        String userId = devUser().getId();
        String nickname = "floci-compat-" + UUID.randomUUID().toString().substring(0, 8);

        Group request = new Group();
        request.setDisplayName(nickname);
        request.setDescription("created by the Graph SDK compatibility test");
        request.setMailEnabled(false);
        request.setMailNickname(nickname);
        request.setSecurityEnabled(true);
        Group created = graph.groups().post(request);
        assertNotNull(created);
        String groupId = created.getId();
        try {
            assertNotNull(groupId);
            assertEquals(nickname, created.getDisplayName());
            assertEquals(nickname, created.getMailNickname());
            assertEquals(Boolean.TRUE, created.getSecurityEnabled());
            assertEquals(Boolean.FALSE, created.getMailEnabled());
            assertNotNull(created.getCreatedDateTime());
            assertTrue(created.getSecurityIdentifier().startsWith("S-1-12-1-"));
            assertTrue(created.getGroupTypes().isEmpty());

            ReferenceCreate member = new ReferenceCreate();
            member.setOdataId("https://graph.microsoft.com/v1.0/directoryObjects/" + userId);
            graph.groups().byGroupId(groupId).members().ref().post(member);
            assertTrue(memberGroups(userId).contains(groupId));

            graph.groups().byGroupId(groupId).members().byDirectoryObjectId(userId).ref().delete();
            assertFalse(memberGroups(userId).contains(groupId));
        } finally {
            graph.groups().byGroupId(groupId).delete();
        }

        ODataError gone = assertThrows(ODataError.class, () -> graph.groups().byGroupId(groupId).delete());
        assertEquals(404, gone.getResponseStatusCode());
        assertEquals("Request_ResourceNotFound", gone.getError().getCode());
    }

    @Test
    @DisplayName("a group missing a required property is refused with Graph's error")
    void groupMissingMailNicknameIsRefused() {
        Group request = new Group();
        request.setDisplayName("floci-compat-invalid");
        request.setMailEnabled(false);
        request.setSecurityEnabled(true);
        ODataError error = assertThrows(ODataError.class, () -> graph.groups().post(request));
        assertEquals(400, error.getResponseStatusCode());
        assertEquals("Request_BadRequest", error.getError().getCode());
        assertEquals("A value is required for property 'mailNickname' of resource 'Group'.", error.getError().getMessage());
    }

    @Test
    @DisplayName("deleting a user that does not exist is a 404")
    void deletingAMissingUser() {
        ODataError error = assertThrows(ODataError.class,
                () -> graph.users().byUserId(UUID.randomUUID().toString()).delete());
        assertEquals(404, error.getResponseStatusCode());
        assertEquals("Request_ResourceNotFound", error.getError().getCode());
    }

    private static List<String> memberGroups(String userId) {
        GetMemberGroupsPostRequestBody body = new GetMemberGroupsPostRequestBody();
        body.setSecurityEnabledOnly(false);
        return graph.users().byUserId(userId).getMemberGroups().post(body).getValue();
    }
}
