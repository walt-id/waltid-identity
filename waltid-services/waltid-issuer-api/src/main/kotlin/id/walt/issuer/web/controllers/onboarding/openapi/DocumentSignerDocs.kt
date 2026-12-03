package id.walt.issuer.web.controllers.onboarding.openapi

import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.issuer.ExampleCertificate
import id.walt.issuer.services.onboarding.models.*
import io.github.smiley4.ktoropenapi.config.RequestConfig
import io.github.smiley4.ktoropenapi.config.ResponsesConfig
import kotlinx.serialization.json.Json

object DocumentSignerDocs {
    val iaCaKeyJwk = IACADocs.response.iacaKey.toString()
    val iaCaPem = IACADocs.response.certificatePEM
    private val iacaSigner = IACASignerData(IACADocs.response.iacaKey, iaCaPem)
    private val issuer = Json.encodeToString(iacaSigner)
    private val issuerUri = requireNotNull(IACADocs.response.certificateData.issuerAlternativeNameConf.uri)
    private val signer = ExampleCertificate("onboarding-signer")
    internal val response = DocumentSignerOnboardingResponse(
        documentSignerKey = signer.key,
        certificatePEM = signer.pem,
        certificateData = DocumentSignerCertificateData(
            country = signer.country,
            commonName = signer.commonName,
            notBefore = signer.data.validity.notBefore,
            notAfter = signer.data.validity.notAfter,
            crlDistributionPointUri = requireNotNull(
                signer.data.extensionCrlDistributionPoints?.distributionPoints?.single()?.distributionPointFullName
            ).single().value,
        ),
        certificateValidationResult = emptyList(),
    )

    internal val localRequest = DocumentSignerOnboardingRequest(
        iacaSigner = iacaSigner,
        certificateData = DocumentSignerCertificateRequestData(
            country = signer.country,
            commonName = signer.commonName,
            crlDistributionPointUri = response.certificateData.crlDistributionPointUri,
            issuerUri = issuerUri,
        ),
    )

    fun requestConfig(): RequestConfig.() -> Unit = {
        body<DocumentSignerOnboardingRequest> {

            description =
                "Input for issuing a new Document Signer (DS) certificate. The request must reference an IACA signer\n" +
                        "(certificate data and signing key) and provide subject metadata and revocation configuration for the generated DS certificate.\n"
            required = true

            example(
                name = "Required data fields & local secp256r1 JWK signing key"
            ) {
                value = localRequest
            }

            example(
                name = "Custom validity period & local secp256r1 JWK signing key"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "notBefore": "${signer.data.validity.notBefore}",
                            "notAfter": "${signer.data.validity.notAfter}",
                            "issuerUri": "$issuerUri"
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "All data fields & local secp256r1 JWK signing key"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "GR",
                            "commonName": "Το καλυτερότερο παράρτημα του Υπουργείου Μεταφορών",
                            "crlDistributionPointUri": "https://crl.gov.gr/ds.crl",
                            "stateOrProvinceName": "Αττική",
                            "organizationName": "Υπουργείο Μεταφορών",
                            "localityName": "Χολαργός",
                            "notBefore": "${signer.data.validity.notBefore}",
                            "notAfter": "${signer.data.validity.notAfter}",
                            "issuerUri": "$issuerUri"
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 TSE signing key with AppRole (Auth)"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "tse",
                            "config": {
                                "server": "http://127.0.0.1:8200/v1/transit",
                                "auth": {
                                    "roleId": "9ec67fde-412a-d000-66fd-ba433560f092",
                                    "secretId": "65015f17-1f22-39f8-9c70-85af514e98f1"
                                }
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 TSE signing key with Username & Password (Auth)"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "tse",
                            "config": {
                                "server": "http://127.0.0.1:8200/v1/transit",
                                "auth": {
                                    "userpassPath": "userpass",
                                    "username": "myuser",
                                    "password": "mypassword"
                                }
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 OCI signing key"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "oci",
                            "config": {
                                "vaultId": "ocid1.vault.oc1.eu-frankfurt-1.enta2fneaadmk",
                                "compartmentId": "ocid1.tenancy.oc1..aaaaaaaaiijfupfvsqwqwgupzdy5yclfzcccmie4ktp2wlgslftv5j7xpk6q"
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 OCI REST API signing key"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "oci",
                            "config": {
                                "tenancyOcid": "ocid1.tenancy.oc1..aaaaaaaaiijfupfvsqwqwgupzdy5yclfzcccmie4ktp2wlgslftv5j7xpk6q",
                                "compartmentOcid": "ocid1.tenancy.oc1..aaaaaaaaiijfupfvsqwqwgupzdy5yclfzcccmie4ktp2wlgslftv5j7xpk6q",
                                "userOcid": "ocid1.user.oc1..aaaaaaaaxjkkfjqxdqk7ldfjrxjmacmbi7sci73rbfiwpioehikavpbtqx5q",
                                "fingerprint": "bb:d4:4b:0c:c8:3a:49:15:7f:87:55:d5:2b:7e:dd:bc",
                                "managementEndpoint": "entaftlvaaemy-management.kms.eu-frankfurt-1.oraclecloud.com",
                                "cryptoEndpoint": "entaftlvaaemy-crypto.kms.eu-frankfurt-1.oraclecloud.com",
                                "signingKeyPem": "-----BEGIN PRIVATE KEY-----\n\n-----END PRIVATE KEY-----\n"
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 AWS REST API signing key with AccessKey (Auth)"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "aws-rest-api",
                            "config": {
                                "auth": {
                                    "accessKeyId": "AKIA........QU5F",
                                    "secretAccessKey": "6YDr..................7Sr",
                                    "region": "eu-central-1"
                                }
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 AWS REST API signing key with Role (Auth)"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "aws-rest-api",
                            "config": {
                                "auth": {
                                    "roleName": "access",
                                    "region": "eu-central-1"
                                }
                            }
                        }
                    }
                """.trimIndent()
                )
            }

            example(
                name = "Required data fields & secp256r1 Azure REST API signing key"
            ) {
                value = Json.decodeFromString<DocumentSignerOnboardingRequest>(
                    """
                    {
                        "iacaSigner": $issuer,
                        "certificateData": {
                            "country": "US",
                            "commonName": "Example DS",
                            "crlDistributionPointUri": "https://iaca.example.com/crl",
                            "issuerUri": "$issuerUri"
                        },
                        "ecKeyGenRequestParams": {
                            "backend": "azure",
                            "config": {
                                "auth": {
                                    "clientId": "client id",
                                    "clientSecret": "client secret",
                                    "tenantId": "tenant id",
                                    "keyVaultUrl": "url to the vault"
                                }
                            }
                        }
                    }
                """.trimIndent()
                )
            }
        }
    }

    fun responsesConfig(): ResponsesConfig.() -> Unit = {
        "200" to {
            description = "Successful Document Signer onboarding response"

            body<DocumentSignerOnboardingResponse> {

                example(
                    name = "Required data fields & local secp256r1 JWK signing key"
                ) {
                    value = response
                }
            }
        }

        "400" to {
            description = "Bad request"
        }

    }
}
