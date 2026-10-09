<template>
    <div v-if="credential.disclosures" class="w-full" :class="{ 'text-[#7B8794]': !selection[credential.id] }">
        <div class="sm:flex justify-between items-center">
            <div @click="toggleDisclosure(credential.id)"
                :class="{ 'font-semibold': disclosureModalState[credential.id] && selection[credential.id], 'text-black-800': selection[credential.id] }"
                class="flex gap-3 items-center cursor-pointer">
                {{ displayType }}
                <svg v-if="disclosureModalState[credential.id]" width="16" height="16" viewBox="0 0 17 10" fill="none"
                    xmlns="http://www.w3.org/2000/svg">
                    <path d="M16 1L8.5 8.5L1 1" stroke="black" stroke-width="1.5" stroke-linecap="round"
                        stroke-linejoin="round" />
                </svg>
                <svg v-else width="16" height="16" viewBox="0 0 10 18" fill="none" xmlns="http://www.w3.org/2000/svg">
                    <path d="M1.25 1.5L8.75 9L1.25 16.5" stroke="#323F4B" stroke-width="1.5" stroke-linecap="round"
                        stroke-linejoin="round" />
                </svg>
            </div>
            <div>
                <div v-if="disclosureModalState[credential.id]" class="flex items-center gap-2">
                    Disclose All
                    <input type="checkbox" :disabled="!selection[credential.id]"
                        class="h-4 w-4 rounded border-gray-300 text-primary-400 focus:ring-primary-500"
                        @click="disclosures[credential.id] = ($event.target as HTMLInputElement)?.checked ? disclosureList : disclosureList.filter(isRequired)"
                        :checked="disclosures[credential.id]?.length === disclosureList?.length" />
                </div>
                <div v-else>
                    {{
                        disclosures[credential.id] === undefined ? `Disclosing 0 of ${disclosureList.length} attributes`
                            : disclosures[credential.id]?.length === disclosureList.length ? "Disclosing all attributes"
                                : `Disclosing ${disclosures[credential.id].length} of ${disclosureList.length} attributes`
                    }}
                </div>
            </div>
        </div>
        <div v-if="disclosureModalState[credential.id]">
            <div class="flex items-center mt-1">
                <div class="flex-1 border-t border-gray-300"></div>
                <div class="mx-3 text-gray-400">Attributes to disclose</div>
                <div class="flex-1 border-t border-gray-300"></div>
            </div>
            <div class="mt-1 divide-y px-10 divide-gray-100">
                <div v-for="(disclosure, disclosureIdx) in disclosureList" :key="disclosureIdx"
                    class="relative flex items-start py-1">
                    <div class="min-w-0 flex-1 text-sm leading-6">
                        <label :for="`disclosure-${credential.id}-${disclosure[0]}`">
                            <span :class="{ 'text-black-800': selection[credential.id] }">
                                {{
                                    disclosure[1].charAt(0).toUpperCase() +
                                    disclosure[1].slice(1)
                                }}
                            </span>
                            <span v-if="isRequired(disclosure)" class="ml-2 text-xs text-gray-400">(required)</span>
                        </label>
                    </div>
                    <div class="ml-3 flex h-6 items-center">
                        <input :id="`disclosure-${credential.id}-${disclosure[0]}`"
                            :name="`disclosure-${disclosure[0]}`"
                            class="h-4 w-4 rounded border-gray-300 text-primary-400 focus:ring-primary-500"
                            type="checkbox" :disabled="!selection[credential.id] || isRequired(disclosure)"
                            :checked="isRequired(disclosure) || (disclosures[credential.id] && disclosures[credential.id].find((elem: Array<string>) => elem[0] === disclosure[0]))"
                            @click="($event.target as HTMLInputElement)?.checked ? addDisclosure(credential.id, disclosure) : removeDisclosure(credential.id, disclosure)" />
                    </div>
                </div>
            </div>
        </div>
    </div>
    <div :class="{ 'text-black-800': selection[credential.id], 'text-[#7B8794]': !selection[credential.id] }" v-else>
        {{ displayType }}
    </div>
    <hr class="my-2 border-gray-200" />
</template>

<script setup lang="ts">
import {parseJwt} from "@waltid-web-wallet/utils/jwt.ts";
import {parseDisclosures} from "@waltid-web-wallet/composables/disclosures.ts";

const props = defineProps<{
    credential: {
        id: string;
        document: string;
        parsedDocument?: Record<string, unknown>;
        disclosures?: string;
        format?: string;
    };
    disclosures: Record<string, Array<Array<string>>>;
    selection: Record<string, boolean>;
    disclosureModalState: Record<string, boolean>;
    toggleDisclosure: (credentialId: string) => void;
    addDisclosure: (credentialId: string, disclosure: string) => void;
    removeDisclosure: (credentialId: string, disclosure: string) => void;
    requiredClaims?: string[];
}>();

// Claims the verifier requires are always disclosed: shown ticked and not editable.
const isRequired = (disclosure: Array<string>) => (props.requiredClaims ?? []).includes(disclosure[1]);

const type = computed(() => {
    const parsed = resolveCredentialPayload(props.credential);
    const parsedType = parsed?.type;
    if (Array.isArray(parsedType) && parsedType.length > 0) {
        return parsedType.at(-1) ?? "Unknown";
    }
    if (typeof parsedType === "string") {
        return parsedType;
    }
    if (typeof parsed?.vct === "string") {
        return parsed.vct.split('/').pop() ?? "Unknown";
    }
    if (typeof parsed?.docType === "string") {
        return parsed.docType;
    }
    return "Unknown";
});
const displayType = computed(() => type.value.replace(/([a-z0-9])([A-Z])/g, "$1 $2"));
const disclosureList = computed(() => parseDisclosures(props.credential.disclosures || ""));

function resolveCredentialPayload(credential: {
    document: string;
    parsedDocument?: Record<string, unknown>;
}) {
    if (credential.parsedDocument) {
        const parsed = credential.parsedDocument as Record<string, any>;
        return (parsed.vc ?? parsed.verifiableCredential ?? parsed) as Record<string, any>;
    }

    if (!credential.document.includes(".")) {
        return null;
    }

    const parsed = parseJwt(credential.document);
    return (parsed?.vc ?? parsed?.verifiableCredential ?? parsed) as Record<string, any>;
}
</script>
