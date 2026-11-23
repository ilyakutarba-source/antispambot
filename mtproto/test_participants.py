import unittest
from datetime import datetime, timezone
from unittest.mock import AsyncMock

from telethon import errors, functions, types

from participants import confirm_deleted, enumerate_members, resolve_supergroup


class ParticipantTest(unittest.IsolatedAsyncioTestCase):
    @staticmethod
    def page(*users):
        members = [types.ChannelParticipant(user_id=u.id, date=datetime.now(timezone.utc)) for u in users]
        return types.channels.ChannelParticipants(count=10, participants=members, chats=[], users=list(users))

    @staticmethod
    def supergroup(channel_id=7, **kwargs):
        return types.Channel(id=channel_id, title="Test", photo=types.ChatPhotoEmpty(),
                             date=datetime.now(timezone.utc), megagroup=True, **kwargs)

    @staticmethod
    def restricted(peer, left=None):
        return types.ChannelParticipantBanned(peer=peer, left=left, kicked_by=99,
                                              date=datetime.now(timezone.utc),
                                              banned_rights=types.ChatBannedRights(until_date=None))

    async def test_resolves_private_supergroup_by_id_as_bot(self):
        result = types.messages.Chats(chats=[self.supergroup(access_hash=42)])
        client = AsyncMock(return_value=result)
        peer = await resolve_supergroup(client, -1000000000007, "-1000000000007")
        self.assertEqual(types.InputChannel(7, 42).to_dict(), peer.to_dict())
        request = client.await_args.args[0]
        self.assertIsInstance(request, functions.channels.GetChannelsRequest)
        self.assertEqual(types.InputChannel(7, 0).to_dict(), request.id[0].to_dict())

    async def test_rejects_unavailable_or_mismatched_chat_from_private_lookup(self):
        unavailable = types.ChannelForbidden(id=7, title="Test", access_hash=42, megagroup=True)
        for channel in (unavailable, self.supergroup(channel_id=8)):
            with self.subTest(channel=channel):
                client = AsyncMock(return_value=types.messages.Chats(chats=[channel]))
                self.assertIsNone(await resolve_supergroup(client, -1000000000007, "-1000000000007"))

    async def test_resolves_public_supergroup_by_username(self):
        client = AsyncMock()
        client.get_entity.return_value = self.supergroup(access_hash=42)
        peer = await resolve_supergroup(client, -1000000000007, "@test_group")
        self.assertEqual(types.InputChannel(7, 42).to_dict(), peer.to_dict())
        client.get_entity.assert_awaited_once_with("@test_group")
        client.assert_not_called()

    async def test_name_is_irrelevant_and_scan_can_be_partial(self):
        active = types.User(id=1, first_name="Deleted Account")
        deleted = types.User(id=2, deleted=True)
        client = AsyncMock(side_effect=[self.page(active, deleted), self.page()])
        total, scanned, candidates, detail = await enumerate_members(client, types.InputChannel(10, 11), 20)
        self.assertEqual((10, {1, 2}, {2}, "api_page_exhausted"), (total, scanned, set(candidates), detail))

    async def test_scan_includes_restricted_members_and_skips_non_members(self):
        skipped = self.page(types.User(id=3, deleted=True), types.User(id=4, deleted=True))
        skipped.participants = [self.restricted(types.PeerUser(3), left=True),
                                self.restricted(types.PeerChannel(4))]
        members = self.page(types.User(id=1), types.User(id=2, deleted=True))
        members.participants[1] = self.restricted(types.PeerUser(2))
        client = AsyncMock(side_effect=[skipped, members, self.page()])

        total, scanned, candidates, detail = await enumerate_members(client, types.InputChannel(10, 11), 20)

        self.assertEqual((10, {1, 2}, {2}, "api_page_exhausted"), (total, scanned, set(candidates), detail))
        self.assertEqual([0, 2, 4], [call.args[0].offset for call in client.await_args_list])

    async def test_targeted_recheck_stops_at_target_and_ignores_other_deleted_accounts(self):
        other = types.User(id=2, deleted=True)
        target = types.User(id=3, deleted=True)
        client = AsyncMock(side_effect=[self.page(other), self.page(target)])
        total, scanned, candidates, detail = await enumerate_members(
            client, types.InputChannel(10, 11), 20, target=3)
        self.assertEqual((10, {2, 3}, {3}, "target_seen"), (total, scanned, set(candidates), detail))
        self.assertEqual(2, client.await_count)

    async def test_deleted_without_access_hash_is_confirmed_from_fresh_page(self):
        deleted = types.User(id=2, deleted=True, min=True)
        client = AsyncMock(return_value=self.page(deleted))
        result = await confirm_deleted(client, types.InputChannel(10, 11), {2: (deleted, 50, 50)})
        self.assertEqual([{"id": 2, "status": "DELETED"}], result)
        request = client.await_args.args[0]
        self.assertIsInstance(request, functions.channels.GetParticipantsRequest)
        self.assertEqual((50, 50, 0), (request.offset, request.limit, request.hash))

    async def test_fresh_page_confirms_restricted_member_and_rejects_departed_user(self):
        deleted = types.User(id=2, deleted=True, min=True)
        departed = types.User(id=3, deleted=True, min=True)
        page = self.page(deleted, departed)
        page.participants = [self.restricted(types.PeerUser(2)),
                             self.restricted(types.PeerUser(3), left=True)]
        client = AsyncMock(return_value=page)
        candidates = {2: (deleted, 0, 100), 3: (departed, 0, 100)}

        result = await confirm_deleted(client, types.InputChannel(10, 11), candidates)

        self.assertEqual([{"id": 2, "status": "DELETED"}, {"id": 3, "status": "UNKNOWN"}], result)
        self.assertEqual(1, client.await_count)

    async def test_missing_user_or_page_shift_is_inconclusive(self):
        deleted = types.User(id=2, deleted=True, access_hash=9)
        client = AsyncMock(side_effect=[[types.UserEmpty(id=2)], self.page()])
        result = await confirm_deleted(client, types.InputChannel(10, 11), {2: (deleted, 0, 100)})
        self.assertEqual([{"id": 2, "status": "UNKNOWN"}], result)

    async def test_flood_error_propagates_to_global_backoff(self):
        deleted = types.User(id=2, deleted=True, access_hash=9)
        client = AsyncMock(side_effect=errors.FloodWaitError(request=None, capture=42))
        with self.assertRaises(errors.FloodWaitError):
            await confirm_deleted(client, types.InputChannel(10, 11), {2: (deleted, 0, 100)})
