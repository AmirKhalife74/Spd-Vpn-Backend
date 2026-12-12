import unittest
from prepare_freemium_pasarguard import drafts


class NativeDraftsTest(unittest.TestCase):
    def inventory(self):
        return dict(pasarguard_version="5.6.0", freemium_inbound_tags=["test-vless-reality"],
                    premium_group_ids=[10], freemium_group_id=20, temporary_template_id=21,
                    rewarded_template_id=22, freemium_role_id=23)

    def test_native_quotas_restricted_role_and_disabled_drafts(self):
        result = drafts(self.inventory())
        self.assertEqual(result['temporary-template.create.json']['expire_duration'], 120)
        self.assertEqual(result['rewarded-template.create.json']['data_limit'], 250_000_000)
        for name in ['temporary-template.create.json', 'rewarded-template.create.json']:
            self.assertFalse(result[name]['reset_usages'])
            self.assertEqual(result[name]['data_limit_reset_strategy'], 'no_reset')
            self.assertTrue(result[name]['is_disabled'])
        role = result['role.create.json']
        self.assertEqual(role['permissions']['users']['update'], {'scope': 1})
        self.assertIsNone(role['permissions']['users']['set_owner'])
        self.assertEqual(role['access']['allowed_group_ids'], [20])
        self.assertEqual(role['access']['allowed_template_ids'], [21, 22])
        self.assertFalse(role['access']['require_template'])
        self.assertEqual(result['admin.create.json']['status'], 'disabled')

    def test_no_premium_group_or_guessed_identifiers(self):
        value = self.inventory(); value['freemium_group_id'] = 10
        with self.assertRaises(ValueError): drafts(value)
        value = self.inventory(); value['freemium_group_id'] = None
        self.assertEqual(drafts(value)['group.create.json']['name'], 'SPD_Freemium')
        self.assertEqual(drafts(value)['role.create.json']['access']['allowed_group_ids'], ['${NEW_FREEMIUM_GROUP_ID}'])

    def test_missing_inbounds_or_unreviewed_version_fails(self):
        value = self.inventory(); value['freemium_inbound_tags'] = []
        with self.assertRaises(ValueError): drafts(value)
        value = self.inventory(); value['pasarguard_version'] = '5.4.1'
        with self.assertRaises(ValueError): drafts(value)


if __name__ == '__main__': unittest.main()
