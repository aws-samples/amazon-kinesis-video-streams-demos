"""Unit tests for kvs_cleanup.py. They use a stubbed client and make no AWS calls.

Run from this directory:
    python -m unittest -v test_kvs_cleanup
"""
import os
import unittest
from datetime import datetime, timedelta, timezone
from unittest import mock

# kvs_cleanup creates its client at import time, so it needs a region. Fake credentials stop
# botocore from looking up real ones, such as a credential_process or instance metadata.
os.environ.setdefault('AWS_DEFAULT_REGION', 'us-west-2')
os.environ.setdefault('AWS_ACCESS_KEY_ID', 'testing')
os.environ.setdefault('AWS_SECRET_ACCESS_KEY', 'testing')

import botocore.exceptions  # noqa: E402
from botocore.stub import Stubber  # noqa: E402

import kvs_cleanup  # noqa: E402

NOW = datetime.now(timezone.utc)
TIME_THRESHOLD = NOW - timedelta(hours=24)
OLD = NOW - timedelta(hours=48)

ACCOUNT_PREFIX = 'arn:aws:kinesisvideo:us-west-2:123456789012'
CHANNEL_REGEX = r'^ScaryTestChannel_[0-9a-zA-Z._-]{16}$'
STREAM_REGEX = r'^WrtcIngestionTestStream_[0-9a-fA-F]{32}$'


def channel(suffix):
    name = f'ScaryTestChannel_{suffix}'
    return {
        'ChannelName': name,
        'ChannelARN': f'{ACCOUNT_PREFIX}:channel/{name}/1700000000000',
        'ChannelStatus': 'ACTIVE',
        'CreationTime': OLD,
        'Version': f'version-{suffix}',
    }


def stream(suffix):
    name = f'WrtcIngestionTestStream_{suffix}'
    return {
        'StreamName': name,
        'StreamARN': f'{ACCOUNT_PREFIX}:stream/{name}/1700000000000',
        'Status': 'ACTIVE',
        'CreationTime': OLD,
        'Version': f'version-{suffix}',
    }


CHANNEL_A = channel('AAAAAAAAAAAAAAAA')
CHANNEL_B = channel('BBBBBBBBBBBBBBBB')
STREAM_A = stream('a' * 32)
STREAM_B = stream('b' * 32)


class KvsCleanupTest(unittest.TestCase):

    def setUp(self):
        self.stubber = Stubber(kvs_cleanup.client)
        self.stubber.activate()
        self.addCleanup(self.stubber.deactivate)
        sleep_patch = mock.patch.object(kvs_cleanup, 'sleep')
        sleep_patch.start()
        self.addCleanup(sleep_patch.stop)

    def tearDown(self):
        self.stubber.assert_no_pending_responses()

    def list_channels(self, *channels):
        self.stubber.add_response('list_signaling_channels', {'ChannelInfoList': list(channels)},
                                  {'MaxResults': 1000})

    def delete_channel(self, info, error_code=None):
        params = {'ChannelARN': info['ChannelARN'], 'CurrentVersion': info['Version']}
        if error_code:
            self.stubber.add_client_error('delete_signaling_channel', service_error_code=error_code,
                                          expected_params=params)
        else:
            self.stubber.add_response('delete_signaling_channel', {}, params)

    def list_streams(self, *streams):
        self.stubber.add_response('list_streams', {'StreamInfoList': list(streams)}, {'MaxResults': 1000})

    def delete_stream(self, info, error_code=None, message=''):
        params = {'StreamARN': info['StreamARN'], 'CurrentVersion': info['Version']}
        if error_code:
            self.stubber.add_client_error('delete_stream', service_error_code=error_code,
                                          service_message=message, expected_params=params)
        else:
            self.stubber.add_response('delete_stream', {}, params)

    def assert_channel_collision_stops_the_run(self, error_code):
        # Another run already deleted channel A, or is deleting it. The run stops before channel B.
        self.list_channels(CHANNEL_A, CHANNEL_B)
        self.delete_channel(CHANNEL_A, error_code)

        with self.assertRaises(kvs_cleanup.AnotherRunIsCleaningUp):
            kvs_cleanup.delete_old_test_channels(CHANNEL_REGEX, False, TIME_THRESHOLD)

    def assert_stream_collision_stops_the_run(self, error_code, message=''):
        self.list_streams(STREAM_A, STREAM_B)
        self.delete_stream(STREAM_A, error_code, message)

        with self.assertRaises(kvs_cleanup.AnotherRunIsCleaningUp):
            kvs_cleanup.delete_old_test_streams(STREAM_REGEX, False, TIME_THRESHOLD)

    def test_channel_already_deleted_stops_the_run(self):
        self.assert_channel_collision_stops_the_run('ResourceNotFoundException')

    def test_channel_being_deleted_stops_the_run(self):
        self.assert_channel_collision_stops_the_run('VersionMismatchException')

    def test_stream_already_deleted_stops_the_run(self):
        self.assert_stream_collision_stops_the_run('ResourceNotFoundException')

    def test_stream_being_deleted_stops_the_run(self):
        self.assert_stream_collision_stops_the_run('VersionMismatchException')

    def test_stream_deleted_at_the_same_moment_stops_the_run(self):
        self.assert_stream_collision_stops_the_run('ResourceInUseException', 'The requested stream is not active.')

    def test_main_stops_cleanly_when_another_run_is_cleaning_up(self):
        # A collision on a stream ends the run with no error, and leaves the channels to the other run.
        with mock.patch.object(kvs_cleanup, 'delete_old_test_streams',
                               side_effect=kvs_cleanup.AnotherRunIsCleaningUp('stream')), \
                mock.patch.object(kvs_cleanup, 'delete_old_test_channels') as delete_channels, \
                mock.patch('sys.argv', ['kvs_cleanup.py']):
            kvs_cleanup.main()

        delete_channels.assert_not_called()

    def test_main_stops_cleanly_on_a_channel_collision(self):
        with mock.patch.object(kvs_cleanup, 'delete_old_test_streams', return_value=(0, 0)), \
                mock.patch.object(kvs_cleanup, 'delete_old_test_channels',
                                  side_effect=kvs_cleanup.AnotherRunIsCleaningUp('channel')) as delete_channels, \
                mock.patch('sys.argv', ['kvs_cleanup.py']):
            kvs_cleanup.main()

        delete_channels.assert_called_once()

    def test_other_channel_delete_errors_still_fail(self):
        self.list_channels(CHANNEL_A)
        self.delete_channel(CHANNEL_A, 'AccessDeniedException')

        with self.assertRaises(botocore.exceptions.ClientError) as context:
            kvs_cleanup.delete_old_test_channels(CHANNEL_REGEX, False, TIME_THRESHOLD)

        self.assertEqual(context.exception.response['Error']['Code'], 'AccessDeniedException')

    def test_other_stream_delete_errors_still_fail(self):
        self.list_streams(STREAM_A)
        self.delete_stream(STREAM_A, 'NotAuthorizedException')

        with self.assertRaises(botocore.exceptions.ClientError) as context:
            kvs_cleanup.delete_old_test_streams(STREAM_REGEX, False, TIME_THRESHOLD)

        self.assertEqual(context.exception.response['Error']['Code'], 'NotAuthorizedException')

    def test_stream_in_use_for_another_reason_still_fails(self):
        self.list_streams(STREAM_A)
        self.delete_stream(STREAM_A, 'ResourceInUseException', 'Some other reason')

        with self.assertRaises(botocore.exceptions.ClientError) as context:
            kvs_cleanup.delete_old_test_streams(STREAM_REGEX, False, TIME_THRESHOLD)

        self.assertEqual(context.exception.response['Error']['Code'], 'ResourceInUseException')

    def test_channel_delete_retries_when_rate_limited(self):
        self.list_channels(CHANNEL_A)
        self.delete_channel(CHANNEL_A, 'ClientLimitExceededException')
        self.delete_channel(CHANNEL_A)

        total, deleted = kvs_cleanup.delete_old_test_channels(CHANNEL_REGEX, False, TIME_THRESHOLD)

        self.assertEqual((total, deleted), (1, 1))


if __name__ == '__main__':
    unittest.main()
