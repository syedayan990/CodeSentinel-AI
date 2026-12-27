import { Link } from 'react-router-dom';
import { Compass } from 'lucide-react';
import { EmptyState } from '../components/ui/Indicators';

export default function NotFoundPage() {
  return (
    <div className="page">
      <div className="panel mt-8">
        <EmptyState
          icon={Compass}
          title="This page does not exist"
          action={
            <Link to="/" className="btn btn--primary">
              Back to overview
            </Link>
          }
        >
          The link may be out of date, or the address was mistyped.
        </EmptyState>
      </div>
    </div>
  );
}
