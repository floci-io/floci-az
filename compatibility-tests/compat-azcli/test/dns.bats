#!/usr/bin/env bats
# Public Azure DNS: a zone and an A record set. Azure answers with the lower-case
# Microsoft.Network/dnszones in type and id, and the upper-case record type in record set
# types and ids; clients such as external-dns parse the record set type.

setup_file() {
    load 'test_helper/common-setup'

    az group create -n "$RG_NAME" -l "$LOCATION" -o none
    az network dns zone create -g "$RG_NAME" -n "$DNS_ZONE_NAME" -o none
    az network dns record-set a add-record -g "$RG_NAME" -z "$DNS_ZONE_NAME" -n www -a 192.0.2.10 -o none
}

setup() {
    load 'test_helper/common-setup'
}

@test "az network dns zone: type and id use Azure's dnszones casing" {
    run az_json network dns zone show -g "$RG_NAME" -n "$DNS_ZONE_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Network/dnszones"
    assert_equal "$(echo "$output" | jq -r '.id')" \
        "/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/dnszones/${DNS_ZONE_NAME}"
}

@test "az network dns record-set a: type and id use Azure's casing" {
    run az_json network dns record-set a show -g "$RG_NAME" -z "$DNS_ZONE_NAME" -n www
    assert_success
    assert_equal "$(echo "$output" | jq -r '.type')" "Microsoft.Network/dnszones/A"
    assert_equal "$(echo "$output" | jq -r '.id')" \
        "/subscriptions/${SUB_ID}/resourceGroups/${RG_NAME}/providers/Microsoft.Network/dnszones/${DNS_ZONE_NAME}/A/www"
    assert_equal "$(echo "$output" | jq -r '.ARecords[0].ipv4Address')" "192.0.2.10"
}

@test "az network dns record-set list: every record set has a dnszones type" {
    run az_json network dns record-set list -g "$RG_NAME" -z "$DNS_ZONE_NAME"
    assert_success
    assert_equal "$(echo "$output" | jq -r '[.[].type] | sort | join(",")')" \
        "Microsoft.Network/dnszones/A,Microsoft.Network/dnszones/NS,Microsoft.Network/dnszones/SOA"
}
