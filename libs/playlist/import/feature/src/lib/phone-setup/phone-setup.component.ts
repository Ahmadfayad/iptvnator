import {
    ChangeDetectionStrategy,
    Component,
    DestroyRef,
    inject,
    output,
    signal,
} from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { TranslatePipe } from '@ngx-translate/core';
import { QRCodeComponent } from 'angularx-qrcode';
import type { UrlXtreamSuggestion } from '../url-upload/url-xtream-suggestion';

type PhoneSetupState = 'starting' | 'waiting' | 'expired' | 'failed';

interface StartReply {
    url: string;
}
interface PollReply {
    status: 'idle' | 'waiting' | 'submitted' | 'expired';
    candidate?: UrlXtreamSuggestion;
}

const POLL_MS = 1500;

/**
 * The Android TV shell's "Add from phone": shows a QR code for a short-lived page on the local
 * network. When the phone submits it, the details come back here and the dialog prefills its regular
 * form; nothing is added until the person confirms on the TV.
 */
@Component({
    selector: 'app-phone-setup',
    templateUrl: './phone-setup.component.html',
    styleUrl: './phone-setup.component.scss',
    changeDetection: ChangeDetectionStrategy.OnPush,
    imports: [MatButtonModule, QRCodeComponent, TranslatePipe],
})
export class PhoneSetupComponent {
    readonly candidateReceived = output<UrlXtreamSuggestion>();

    readonly state = signal<PhoneSetupState>('starting');
    readonly url = signal('');

    private timer: ReturnType<typeof setTimeout> | undefined;
    private alive = true;

    constructor() {
        inject(DestroyRef).onDestroy(() => {
            this.alive = false;
            clearTimeout(this.timer);
            void fetch('/api/phone-setup/stop', { method: 'POST' }).catch(
                () => undefined
            );
        });
        void this.start();
    }

    async start(): Promise<void> {
        clearTimeout(this.timer);
        this.state.set('starting');
        try {
            const response = await fetch('/api/phone-setup/start', {
                method: 'POST',
            });
            if (!response.ok) throw new Error(String(response.status));
            const reply = (await response.json()) as StartReply;
            if (!this.alive) return;
            this.url.set(reply.url);
            this.state.set('waiting');
            this.schedulePoll();
        } catch {
            if (this.alive) this.state.set('failed');
        }
    }

    private schedulePoll(): void {
        this.timer = setTimeout(() => void this.poll(), POLL_MS);
    }

    private async poll(): Promise<void> {
        try {
            const response = await fetch('/api/phone-setup/poll', {
                cache: 'no-store',
            });
            if (!response.ok) throw new Error(String(response.status));
            const reply = (await response.json()) as PollReply;
            if (!this.alive) return;
            if (reply.status === 'submitted' && reply.candidate) {
                this.candidateReceived.emit(reply.candidate);
                return;
            }
            if (reply.status === 'waiting') {
                this.schedulePoll();
                return;
            }
            this.state.set('expired');
        } catch {
            if (this.alive) this.state.set('failed');
        }
    }
}
